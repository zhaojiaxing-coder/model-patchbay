package com.modelpatchbay.business.faq;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.modelpatchbay.business.faq.persistence.KnowledgeMapper;

import dev.langchain4j.model.embedding.onnx.bgesmallzhv15q.BgeSmallZhV15QuantizedEmbeddingModel;

import lombok.AllArgsConstructor;
import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;

@Component
@ConditionalOnProperty(name = "KB_ENABLED", havingValue = "true")
@RequiredArgsConstructor
final class KnowledgeIndexBuilder {
    private static final int VECTOR_DIMENSIONS = 512;
    private static final int MAX_FAILURES = 4;
    private static final int RETRY_DELAY_SECONDS = 5;
    static final String MODEL = "bge-small-zh-v1.5-q/1.25.0-beta35/whole-v1";
    private final KnowledgeMapper mapper;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final BgeSmallZhV15QuantizedEmbeddingModel model =
            new BgeSmallZhV15QuantizedEmbeddingModel();

    @lombok.Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    @JsonPropertyOrder({"id", "question", "answer", "keywords", "version"})
    static class Document {
        String id;
        String question;
        String answer;
        String keywords;
        String version;

        String text() {
            return question + " " + keywords.replace('|', ' ') + " " + answer;
        }
    }

    static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    String submit(String source) {
        if (!Set.of("demo", "demo-hours").contains(source))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var docs =
                FaqCorpus.load().stream()
                        .map(
                                e -> {
                                    boolean revised =
                                            source.equals("demo-hours")
                                                    && e.getId().equals("faq-service-hours");
                                    return new Document(
                                            e.getId(),
                                            e.getQuestion(),
                                            revised
                                                    ? e.getAnswer().replace("18:00", "19:00")
                                                    : e.getAnswer(),
                                            e.getKeywords(),
                                            revised ? "demo-hours-v3" : e.getVersion());
                                })
                        .toList();
        String manifest = json.writeValueAsString(docs);
        String id = hash(MODEL + manifest);
        tx.executeWithoutResult(
                s -> {
                    if (mapper.insertVersionIfAbsent(id, manifest, MODEL) == 0) return;
                    mapper.insertBuild(id, docs.size());
                    enqueue(id, 0, false);
                });
        return id;
    }

    private void enqueue(String id, int generation, boolean dead) {
        String event = UUID.randomUUID().toString();
        mapper.insertOutboxEvent(
                event,
                id,
                generation,
                "kb.build",
                dead ? "kb.dead" : "kb.build.requested",
                json.writeValueAsString(
                        Map.of("event", event, "version", id, "generation", generation)),
                generation * RETRY_DELAY_SECONDS);
    }

    List<Document> documents(String id) {
        String data = mapper.findManifest(id, MODEL);
        if (!hash(MODEL + data).equals(id)) throw new IllegalStateException("manifest mismatch");
        return List.of(json.readValue(data, Document[].class));
    }

    String embed(String text) {
        float[] vector = model.embed(text).content().vector();
        if (vector.length != VECTOR_DIMENSIONS) throw new IllegalStateException("wrong dimension");
        return Arrays.toString(vector);
    }

    @Scheduled(fixedDelay = 5000)
    void reclaim() {
        tx.executeWithoutResult(
                s ->
                        mapper.reclaimExpiredBuilds()
                                .forEach(
                                        row ->
                                                scheduleRetryOrDeadLetter(
                                                        row.getVersion(), row.getFailures())));
    }

    void build(String id, int generation) {
        String token = UUID.randomUUID().toString();
        if (mapper.claimBuild(token, id, generation) == 0) return;
        try {
            var docs = documents(id);
            for (Document d : docs) {
                String digest = hash(d.text());
                if (mapper.existsChunk(id, d.id, digest)) continue;
                String vector = embed(d.text());
                tx.executeWithoutResult(
                        s -> {
                            if (mapper.advanceBuildLease(id, token) != 1)
                                throw new IllegalStateException("lost lease");
                            mapper.insertChunk(id, d.id, digest, vector);
                        });
            }
            tx.executeWithoutResult(
                    s -> {
                        if (mapper.completeBuild(id, token) != 1)
                            throw new IllegalStateException("lost lease");
                        mapper.updateVersionState(id, "VALIDATING");
                        validate(id, docs);
                        mapper.updateVersionState(id, "READY");
                    });
        } catch (RuntimeException failure) {
            tx.executeWithoutResult(
                    s -> {
                        var failures =
                                mapper.failBuild(
                                        failure.getClass().getSimpleName(), id, token);
                        if (failures.isEmpty()) return;
                        int failureCount = failures.getFirst();
                        scheduleRetryOrDeadLetter(id, failureCount);
                    });
        }
    }

    private void scheduleRetryOrDeadLetter(String version, int failureCount) {
        boolean exhausted = failureCount >= MAX_FAILURES;
        if (exhausted) {
            mapper.updateVersionState(version, "FAILED");
        }
        enqueue(version, failureCount, exhausted);
    }

    void validate(String id, List<Document> docs) {
        var expected =
                docs.stream().collect(Collectors.toMap(Document::getId, d -> hash(d.text())));
        var actual = new HashMap<String, String>();
        for (var row : mapper.listChunkDigests(id)) {
            actual.put(row.getDoc(), row.getDigest());
        }
        if (!actual.equals(expected)) throw new IllegalStateException("incomplete index");
    }
}
