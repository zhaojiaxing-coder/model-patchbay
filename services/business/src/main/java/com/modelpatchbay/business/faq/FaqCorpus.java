package com.modelpatchbay.business.faq;

import com.modelpatchbay.business.faq.model.FaqEntry;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class FaqCorpus {
    private FaqCorpus() {}

    static List<FaqEntry> load() {
        List<FaqEntry> entries;
        try (InputStream input =
                        Objects.requireNonNull(
                                FaqCorpus.class.getResourceAsStream("/faq/knowledge.tsv"),
                                "FAQ corpus missing");
                var reader =
                        new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            List<FaqEntry> loaded = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (String line : reader.lines().toList()) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] columns = line.split("\t", -1);
                if (columns.length != 5
                        || Arrays.stream(columns).anyMatch(String::isBlank)
                        || !ids.add(columns[0]))
                    throw new IllegalStateException("Invalid FAQ corpus");
                loaded.add(
                        new FaqEntry(columns[0], columns[2], columns[4], columns[3], columns[1]));
            }
            if (loaded.isEmpty()) throw new IllegalStateException("Empty FAQ corpus");
            entries = List.copyOf(loaded);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot load FAQ corpus", exception);
        }
        return entries;
    }
}
