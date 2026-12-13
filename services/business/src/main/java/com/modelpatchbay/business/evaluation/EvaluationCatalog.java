package com.modelpatchbay.business.evaluation;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
class EvaluationCatalog {
    private final Map<String,Object> manifest;
    private final boolean accepting;
    private final ReplayKnowledge knowledge;

    EvaluationCatalog(ObjectMapper mapper, @Value("${EVAL_MANIFEST:}") String path,
                      @Value("${EVAL_ACCEPT:true}") boolean accepting, ReplayKnowledge knowledge) throws IOException {
        this.knowledge = knowledge;
        this.accepting = accepting;
        manifest = path.isBlank() ? Map.of() :
                mapper.readValue(Files.readString(Path.of(path)), new TypeReference<>() {});
    }

    Map<String,Object> freeze(String type, Map<String,Object> input) {
        if (!accepting || manifest.isEmpty())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "evaluations disabled");
        boolean gateway = type.equals("gateway_compare");
        Set<String> allowed = gateway
                ? Set.of("dataset","split","profile","budget","max_output_tokens")
                : Set.of("dataset","split","strict","environment");
        if (!allowed.containsAll(input.keySet()) || input.values().stream().anyMatch(Objects::isNull))
            throw invalid();
        if (!(input.get("dataset") instanceof String dataset)
                || !Set.of("seed","business_contracts").contains(dataset)) throw invalid();
        Object split = input.getOrDefault("split", "all");
        if (!Set.of("dev","holdout","all").contains(split)) throw invalid();
        if (!(manifest.get(dataset) instanceof Map<?,?> data)
                || !(data.get("turns") instanceof Map<?,?> counts)
                || !(counts.get(split) instanceof Number count)
                || count.intValue() < 1 || count.intValue() > 500
                || manifest.get(type)==null) throw invalid();
        var config = new TreeMap<String,Object>();
        config.put("dataset", dataset);
        config.put("split", split);
        config.put("manifest", data);
        config.put("runtime",manifest.get(type));
        if (gateway) {
            Object profile = input.getOrDefault("profile", "rule");
            if (!Set.of("rule","multi_signal","all_cheap","all_strong","keyword","context","history",
                    "no_history","no_keyword","no_context").contains(profile)) throw invalid();
            if (!(input.getOrDefault("max_output_tokens", 128) instanceof Integer tokens)
                    || tokens < 1 || tokens > 4096) throw invalid();
            String raw = String.valueOf(input.getOrDefault("budget","1"));
            if (!raw.matches("[0-9]{1,3}([.][0-9]{1,6})?")) throw invalid();
            BigDecimal budget = new BigDecimal(raw);
            if (budget.signum() <= 0 || budget.compareTo(BigDecimal.valueOf(100)) > 0) throw invalid();
            config.put("profile",profile);
            config.put("budget",budget.stripTrailingZeros().toPlainString());
            config.put("max_output_tokens",tokens);
        } else {
            if (!"local".equals(input.getOrDefault("environment","local"))
                    || !(input.getOrDefault("strict",false) instanceof Boolean strict)) throw invalid();
            config.put("knowledge", knowledge.snapshot());
            config.put("strict", strict);
            config.put("environment","local");
        }
        return config;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid evaluation input");
    }
}
