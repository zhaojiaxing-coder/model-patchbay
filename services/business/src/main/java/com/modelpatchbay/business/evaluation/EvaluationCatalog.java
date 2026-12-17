package com.modelpatchbay.business.evaluation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;

@Component
class EvaluationCatalog {
    private enum Dataset {
        SEED,
        BUSINESS_CONTRACTS
    }

    private enum Split {
        DEV,
        HOLDOUT,
        ALL
    }

    private enum Profile {
        RULE,
        MULTI_SIGNAL,
        ALL_CHEAP,
        ALL_STRONG,
        KEYWORD,
        CONTEXT,
        HISTORY,
        NO_HISTORY,
        NO_KEYWORD,
        NO_CONTEXT
    }

    private static final int MAX_TURNS = 500;
    private static final int DEFAULT_OUTPUT_TOKENS = 128;
    private static final int MAX_OUTPUT_TOKENS = 4096;
    private static final BigDecimal MAX_BUDGET = BigDecimal.valueOf(100);

    private final Map<String, Object> manifest;
    private final boolean accepting;
    private final ReplayKnowledge knowledge;

    EvaluationCatalog(
            ObjectMapper mapper,
            @Value("${EVAL_MANIFEST:}") String path,
            @Value("${EVAL_ACCEPT:true}") boolean accepting, ReplayKnowledge knowledge)
            throws IOException {
        this.knowledge = knowledge;
        this.accepting = accepting;
        manifest =
                path.isBlank()
                        ? Map.of()
                        : mapper.readValue(
                                Files.readString(Path.of(path)), new TypeReference<>() {});
    }

    Map<String, Object> freeze(String type, Map<String, Object> input) {
        if (!accepting || manifest.isEmpty())
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "evaluations disabled");
        boolean gateway = type.equals("gateway_compare");
        Set<String> allowed =
                gateway
                        ? Set.of("dataset", "split", "profile", "budget", "max_output_tokens")
                        : Set.of("dataset", "split", "strict", "environment");
        if (!allowed.containsAll(input.keySet())
                || input.values().stream().anyMatch(Objects::isNull)) throw invalid();
        if (!(input.get("dataset") instanceof String dataset)
                || !matches(Dataset.values(), dataset)) throw invalid();
        Object split = input.getOrDefault("split", "all");
        if (!matches(Split.values(), split)) throw invalid();
        if (!(manifest.get(dataset) instanceof Map<?, ?> data)
                || !(data.get("turns") instanceof Map<?, ?> counts)
                || !(counts.get(split) instanceof Number count)
                || count.intValue() < 1
                || count.intValue() > MAX_TURNS
                || manifest.get(type) == null) throw invalid();
        var config = new TreeMap<String, Object>();
        config.put("dataset", dataset);
        config.put("split", split);
        config.put("manifest", data);
        config.put("runtime", manifest.get(type));
        if (gateway) {
            Object profile = input.getOrDefault("profile", "rule");
            if (!matches(Profile.values(), profile)) throw invalid();
            if (!(input.getOrDefault("max_output_tokens", DEFAULT_OUTPUT_TOKENS)
                            instanceof Integer tokens)
                    || tokens < 1
                    || tokens > MAX_OUTPUT_TOKENS) throw invalid();
            String raw = String.valueOf(input.getOrDefault("budget", "1"));
            if (!raw.matches("[0-9]{1,3}([.][0-9]{1,6})?")) throw invalid();
            BigDecimal budget = new BigDecimal(raw);
            if (budget.signum() <= 0 || budget.compareTo(MAX_BUDGET) > 0) throw invalid();
            config.put("profile", profile);
            config.put("budget", budget.stripTrailingZeros().toPlainString());
            config.put("max_output_tokens", tokens);
        } else {
            if (!"local".equals(input.getOrDefault("environment", "local"))
                    || !(input.getOrDefault("strict", false) instanceof Boolean strict))
                throw invalid();
            config.put("knowledge", knowledge.snapshot());
            config.put("strict", strict);
            config.put("environment", "local");
        }
        return config;
    }

    // Compare the exact lowercase wire spelling. Uppercase aliases are not valid input.
    private static boolean matches(Enum<?>[] options, Object value) {
        return Arrays.stream(options)
                .anyMatch(option -> option.name().toLowerCase(Locale.ROOT).equals(value));
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid evaluation input");
    }
}
