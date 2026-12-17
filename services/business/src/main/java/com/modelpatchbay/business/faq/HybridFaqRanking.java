package com.modelpatchbay.business.faq;

import com.modelpatchbay.business.faq.model.FaqEntry;
import com.modelpatchbay.business.faq.model.FaqHit;

import lombok.Value;

import java.util.*;

/** Reciprocal rank fusion. A document contributes at most once per channel. */
final class HybridFaqRanking {
    static final int TOP_K = 3;
    private static final int FUSION_OFFSET = 60;
    private static final double MIN_VECTOR_SCORE = 0.65;

    private HybridFaqRanking() {}

    @Value
    @io.swagger.v3.oas.annotations.media.Schema(name = "Hit")
    static class RankedHit {
        String id;
        String title;
        String version;
        int rank;
        double score;
    }

    static List<RankedHit> rank(List<FaqHit> hits) {
        List<RankedHit> ranked = new ArrayList<>();
        for (FaqHit hit : hits) {
            var entry = hit.getEntry();
            ranked.add(
                    new RankedHit(
                            entry.getId(),
                            entry.getQuestion(),
                            entry.getVersion(),
                            ranked.size() + 1,
                            hit.getScore()));
        }
        return ranked;
    }

    static List<RankedHit> combine(
            Map<String, FaqEntry> entries, List<RankedHit> lexical, List<RankedHit> vectors) {
        var textIds = lexical.stream().map(RankedHit::getId).toList();
        var vectorIds =
                vectors.stream()
                        .filter(hit -> hit.score >= MIN_VECTOR_SCORE)
                        .map(RankedHit::getId)
                        .toList();
        List<RankedHit> results = new ArrayList<>();
        for (String id : fuse(textIds, vectorIds)) {
            double score = contribution(textIds, id) + contribution(vectorIds, id);
            var entry = entries.get(id);
            results.add(
                    new RankedHit(
                            id,
                            entry.getQuestion(),
                            entry.getVersion(),
                            results.size() + 1,
                            score));
        }
        return results;
    }

    static List<String> fuse(List<String> lexical, List<String> semantic) {
        Map<String, Double> scores = new HashMap<>();
        for (var channel : List.of(lexical, semantic)) {
            int rank = 0;
            for (String id : new LinkedHashSet<>(channel)) {
                scores.merge(id, 1.0 / (FUSION_OFFSET + ++rank), Double::sum);
            }
        }
        return scores.keySet().stream()
                .sorted(
                        Comparator.<String>comparingDouble(scores::get)
                                .reversed()
                                .thenComparing(String::compareTo))
                .limit(TOP_K)
                .toList();
    }

    private static double contribution(List<String> channel, String id) {
        int index = channel.indexOf(id);
        return index < 0 ? 0 : 1.0 / (FUSION_OFFSET + 1 + index);
    }
}
