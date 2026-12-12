package com.modelpatchbay.business.faq.search;

import com.modelpatchbay.business.faq.model.FaqEntry;
import com.modelpatchbay.business.faq.model.FaqHit;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public final class KeywordFaqRetriever implements FaqRetriever {
    private final List<FaqEntry> entries;

    public KeywordFaqRetriever(List<FaqEntry> entries) {
        this.entries = List.copyOf(entries);
    }

    @Override
    public List<FaqHit> search(String text, int limit) {
        if (text == null || text.isBlank() || limit <= 0) return List.of();
        String normalized = normalize(text);
        return entries.stream().map(entry -> new FaqHit(entry, score(normalized, entry)))
                .filter(hit -> hit.getScore() > 0)
                .sorted(Comparator.comparingDouble(FaqHit::getScore).reversed()
                        .thenComparing(hit -> hit.getEntry().getId()))
                .limit(Math.min(limit, 3)).toList();
    }

    private int score(String text, FaqEntry entry) {
        int score = 0;
        for (String keyword : entry.getKeywords().split("\\|")) {
            if (text.contains(normalize(keyword))) score += keyword.length();
        }
        return score;
    }

    private String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", "");
    }

    @Override
    public void close() {
        // No index resources.
    }
}
