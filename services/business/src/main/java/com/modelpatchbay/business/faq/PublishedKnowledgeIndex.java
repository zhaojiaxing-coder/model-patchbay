package com.modelpatchbay.business.faq;

import static com.modelpatchbay.business.faq.HybridFaqRanking.TOP_K;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import com.modelpatchbay.business.faq.HybridFaqRanking.RankedHit;
import com.modelpatchbay.business.faq.model.*;
import com.modelpatchbay.business.faq.persistence.KnowledgeMapper;
import com.modelpatchbay.business.faq.search.*;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** Retain published readers until shutdown for in-flight queries. */
@Component
@ConditionalOnProperty(name = "KB_ENABLED", havingValue = "true")
final class PublishedKnowledgeIndex {
    private final KnowledgeIndexBuilder builder;
    private final KnowledgeMapper mapper;
    private final TransactionTemplate tx;
    private final UUID node = UUID.randomUUID();
    private final Map<String, IndexReader> readers = new ConcurrentHashMap<>();
    private final boolean hybrid;

    @lombok.Value
    static class IndexReader {
        Map<String, FaqEntry> entries;
        LuceneFaqIndex lucene;
        KeywordFaqRetriever keywords;
    }

    @lombok.Value
    static class Comparison {
        String version;
        List<RankedHit> keyword;
        List<RankedHit> lucene;
        List<RankedHit> vector;
        List<RankedHit> hybrid;
        boolean degraded;
        Map<String, Long> micros;
    }

    PublishedKnowledgeIndex(
            KnowledgeMapper mapper,
            TransactionTemplate tx,
            KnowledgeIndexBuilder builder,
            @Value("${KB_HYBRID:false}") boolean hybrid) {
        this.mapper = mapper;
        this.tx = tx;
        this.builder = builder;
        this.hybrid = hybrid;
    }

    @Scheduled(fixedDelay = 5000)
    void refresh() {
        String nodeId = node.toString();
        mapper.heartbeatNode(nodeId);
        for (String id : mapper.listLoadableVersions()) {
            readers.computeIfAbsent(id, this::open);
            mapper.markNodeReady(nodeId, id);
        }
    }

    private IndexReader open(String id) {
        var docs = builder.documents(id);
        builder.validate(id, docs);
        var entries =
                docs.stream()
                        .map(
                                doc ->
                                        new FaqEntry(
                                                doc.getId(),
                                                doc.getQuestion(),
                                                doc.getAnswer(),
                                                doc.getKeywords(),
                                                doc.getVersion() + "@" + id))
                        .toList();
        var lucene = new LuceneFaqIndex(entries);
        if (lucene.search("退款到账", TOP_K).isEmpty())
            throw new IllegalStateException("invalid reader");
        return new IndexReader(
                entries.stream().collect(Collectors.toMap(FaqEntry::getId, e -> e)),
                lucene,
                new KeywordFaqRetriever(entries));
    }

    List<Map<String, Object>> status() {
        return mapper.listVersionStatuses();
    }

    String active() {
        return mapper.findActiveVersion();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "index not ready");
    }

    void activate(String id, String previous) {
        tx.executeWithoutResult(
                s -> {
                    String old = mapper.lockActiveVersion();
                    if (!Objects.equals(old, previous))
                        throw new ResponseStatusException(HttpStatus.CONFLICT);
                    if (id.equals(old)) return;
                    if (!readers.containsKey(id)) throw unavailable();
                    builder.validate(id, builder.documents(id));
                    if (mapper.insertPublicationIfAllReady(old, id) != 1) throw unavailable();
                    mapper.retireVersion(old);
                    if (mapper.activateVersion(id) != 1) throw unavailable();
                    mapper.updateActiveVersion(id);
                });
    }

    List<FaqHit> search(String query, int limit) {
        String version = active();
        if (version == null) return null;
        var reader = readerFor(version);
        if (!hybrid) return reader.lucene.search(query, limit);
        return compare(version, reader, query).hybrid.stream()
                .limit(limit)
                .map(hit -> new FaqHit(reader.entries.get(hit.getId()), hit.getScore()))
                .toList();
    }

    Comparison compare(String query) {
        String version = active();
        return compare(version, readerFor(version), query);
    }

    private IndexReader readerFor(String version) {
        var reader = version == null ? null : readers.get(version);
        if (reader == null) throw unavailable();
        return reader;
    }

    private Comparison compare(String version, IndexReader reader, String query) {
        long started = System.nanoTime();
        var keywords = HybridFaqRanking.rank(reader.keywords.search(query, TOP_K));
        long keywordEnd = System.nanoTime();
        var lexical = HybridFaqRanking.rank(reader.lucene.search(query, TOP_K));
        long lexicalEnd = System.nanoTime();
        long embeddingEnd = lexicalEnd;
        List<RankedHit> vectors = List.of();
        try {
            var vector = builder.embed("为这个句子生成表示以用于检索相关文章：" + query);
            embeddingEnd = System.nanoTime();
            vectors =
                    HybridFaqRanking.rank(
                            mapper.searchVector(version, vector, TOP_K).stream()
                                    .map(
                                            row ->
                                                    new FaqHit(
                                                            reader.entries.get(row.getDoc()),
                                                            row.getScore()))
                                    .toList());
        } catch (RuntimeException unavailable) {
            // Keep lexical results and report degradation when vector search fails.
        }
        long vectorEnd = System.nanoTime();
        var mixed = HybridFaqRanking.combine(reader.entries, lexical, vectors);
        long fusionEnd = System.nanoTime();
        return new Comparison(
                version,
                keywords,
                lexical,
                vectors,
                mixed,
                vectors.isEmpty(),
                Map.of(
                        "keyword", NANOSECONDS.toMicros(keywordEnd - started),
                        "lucene", NANOSECONDS.toMicros(lexicalEnd - keywordEnd),
                        "embedding", NANOSECONDS.toMicros(embeddingEnd - lexicalEnd),
                        "vector", NANOSECONDS.toMicros(vectorEnd - embeddingEnd),
                        "fusion", NANOSECONDS.toMicros(fusionEnd - vectorEnd)));
    }

    @PreDestroy
    void close() throws IOException {
        for (var reader : readers.values()) reader.lucene.close();
    }
}
