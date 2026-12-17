package com.modelpatchbay.business.faq;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import dev.langchain4j.model.embedding.onnx.bgesmallzhv15q.BgeSmallZhV15QuantizedEmbeddingModel;

import lombok.AllArgsConstructor;
import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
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
    private final JdbcTemplate db;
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
                    if (db.update(
                                    "INSERT INTO kb_versions(version,manifest,model,dimension,state) VALUES(?,?,?,512,'BUILDING') ON CONFLICT DO NOTHING",
                                    id,
                                    manifest,
                                    MODEL)
                            == 0) return;
                    db.update("INSERT INTO kb_builds(version,total) VALUES(?,?)", id, docs.size());
                    enqueue(id, 0, false);
                });
        return id;
    }

    private void enqueue(String id, int generation, boolean dead) {
        String event = UUID.randomUUID().toString();
        db.update(
                """
            INSERT INTO outbox_events(event_id,kb_version,generation,event_type,routing_key,payload,available_at)
            VALUES(?,?,?,?,?,?::jsonb,now()+? * interval '1 second')
            """,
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
        String data =
                db.queryForObject(
                        "SELECT manifest FROM kb_versions WHERE version=? AND model=? AND dimension=512",
                        String.class,
                        id,
                        MODEL);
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
                        db.queryForList(
                                        """
            UPDATE kb_builds SET token=NULL,lease_until=NULL,error='expired',failures=failures+1
            WHERE lease_until<clock_timestamp() RETURNING version,failures
            """)
                                .forEach(
                                        row -> {
                                            String id = (String) row.get("version");
                                            int failureCount = (int) row.get("failures");
                                            scheduleRetryOrDeadLetter(id, failureCount);
                                        }));
    }

    void build(String id, int generation) {
        UUID token = UUID.randomUUID();
        if (db.update(
                        """
            UPDATE kb_builds b SET token=?,lease_until=now()+interval '60 seconds'
            FROM kb_versions v WHERE b.version=? AND v.version=b.version AND v.state='BUILDING'
            AND failures=? AND token IS NULL
            """,
                        token,
                        id,
                        generation)
                == 0) return;
        try {
            var docs = documents(id);
            for (Document d : docs) {
                String digest = hash(d.text());
                if (db.queryForObject(
                        "SELECT EXISTS(SELECT FROM kb_chunks WHERE version=? AND doc=? AND digest=?)",
                        Boolean.class,
                        id,
                        d.id,
                        digest)) continue;
                String vector = embed(d.text());
                tx.executeWithoutResult(
                        s -> {
                            if (db.update(
                                            """
                        UPDATE kb_builds SET completed=completed+1,lease_until=clock_timestamp()+interval '60 seconds'
                        WHERE version=? AND token=? AND lease_until>clock_timestamp()
                        """,
                                            id,
                                            token)
                                    != 1) throw new IllegalStateException("lost lease");
                            db.update(
                                    "INSERT INTO kb_chunks(version,doc,digest,embedding) VALUES(?,?,?,?::vector)",
                                    id,
                                    d.id,
                                    digest,
                                    vector);
                        });
            }
            tx.executeWithoutResult(
                    s -> {
                        if (db.update(
                                        """
                    UPDATE kb_builds SET token=NULL,lease_until=NULL,error=NULL
                    WHERE version=? AND token=? AND completed=total AND lease_until>clock_timestamp()
                    """,
                                        id,
                                        token)
                                != 1) throw new IllegalStateException("lost lease");
                        db.update("UPDATE kb_versions SET state='VALIDATING' WHERE version=?", id);
                        validate(id, docs);
                        db.update("UPDATE kb_versions SET state='READY' WHERE version=?", id);
                    });
        } catch (RuntimeException failure) {
            tx.executeWithoutResult(
                    s -> {
                        var failures =
                                db.queryForList(
                                        """
                    UPDATE kb_builds SET failures=failures+1,error=?,token=NULL,lease_until=NULL
                    WHERE version=? AND token=? RETURNING failures
                    """,
                                        Integer.class,
                                        failure.getClass().getSimpleName(),
                                        id,
                                        token);
                        if (failures.isEmpty()) return;
                        int failureCount = failures.getFirst();
                        scheduleRetryOrDeadLetter(id, failureCount);
                    });
        }
    }

    private void scheduleRetryOrDeadLetter(String version, int failureCount) {
        boolean exhausted = failureCount >= MAX_FAILURES;
        if (exhausted) {
            db.update("UPDATE kb_versions SET state='FAILED' WHERE version=?", version);
        }
        enqueue(version, failureCount, exhausted);
    }

    void validate(String id, List<Document> docs) {
        var expected =
                docs.stream().collect(Collectors.toMap(Document::getId, d -> hash(d.text())));
        var actual = new HashMap<String, String>();
        db.query(
                "SELECT doc,digest FROM kb_chunks WHERE version=? AND vector_dims(embedding)=512",
                (org.springframework.jdbc.core.RowCallbackHandler)
                        r -> {
                            actual.put(r.getString(1), r.getString(2));
                        },
                id);
        if (!actual.equals(expected)) throw new IllegalStateException("incomplete index");
    }
}
