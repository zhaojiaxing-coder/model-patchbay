package com.modelpatchbay.business.evaluation;

import static org.assertj.core.api.Assertions.*;

import com.modelpatchbay.business.evaluation.contract.EvaluationContract.CreateEvaluationRequest;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.stream.IntStream;

@SpringBootTest(
        properties = {
            "spring.datasource.url=${BUSINESS_TEST_DB_URL}",
            "EVAL_MANIFEST=src/test/resources/evaluation.json"
        })
@EnabledIfEnvironmentVariable(named = "BUSINESS_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class EvaluationJobTest {
    @Autowired EvaluationService jobs;
    @Autowired EvaluationLeaseService claims;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate transactions;
    final String key = UUID.randomUUID().toString();
    final CreateEvaluationRequest request =
            new CreateEvaluationRequest("gateway_compare", Map.of("dataset", "seed"), key);

    @AfterEach
    void cleanup() {
        for (String table :
                new String[] {
                    "evaluation_job_events",
                    "evaluation_results",
                    "evaluation_reports",
                    "outbox_events",
                    "evaluation_jobs"
                }) {
            db.update(
                    "DELETE FROM "
                            + table
                            + " WHERE job_id IN (SELECT job_id FROM evaluation_jobs WHERE submission_key=?)",
                    key);
        }
    }

    // Iteration plan 2A and 2C. No duplicate jobs, publishes or owners under contention.
    @Test
    void concurrentSubmitClaimAndTakeover() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var barrier = new CyclicBarrier(20);
            var tasks =
                    IntStream.range(0, 20)
                            .mapToObj(
                                    i ->
                                            pool.submit(
                                                    () -> {
                                                        barrier.await(10, TimeUnit.SECONDS);
                                                        return jobs.submit(request).getJobId();
                                                    }))
                            .toList();
            String id = tasks.getFirst().get();
            for (var task : tasks) assertThat(task.get()).isEqualTo(id);
            String event =
                    db.queryForObject(
                            "SELECT event_id FROM outbox_events WHERE job_id=?", String.class, id);
            var contenders =
                    IntStream.range(0, 20)
                            .mapToObj(
                                    i ->
                                            pool.submit(
                                                    () -> {
                                                        barrier.await(10, TimeUnit.SECONDS);
                                                        return claims.claim(id, event, 0);
                                                    }))
                            .toList();
            int won = 0;
            String token = null;
            for (var task : contenders) {
                var claim = task.get();
                if (claim != null) {
                    won++;
                    token = claim.getToken();
                }
            }
            assertThat(won).isOne();
            String stale = token;
            // Hold the row until the explicit reaper runs. Other cached Spring contexts
            // also schedule SKIP LOCKED scans on this database.
            transactions.executeWithoutResult(
                    status -> {
                        db.update(
                                "UPDATE evaluation_jobs SET lease_until=now()-interval '1 second' WHERE job_id=?",
                                id);
                        claims.reap();
                    });
            assertThat(jobs.get(id).getStatus()).isEqualTo("RETRY_WAIT");
            assertThat(claims.claim(id, event, 0)).isNull();
            assertThatThrownBy(() -> claims.renew(id, stale))
                    .isInstanceOf(ResponseStatusException.class);
            assertThat(jobs.cancel(id).getStatus()).isEqualTo("CANCELLED");
            assertThat(jobs.cancel(id).getStatus()).isEqualTo("CANCELLED");
        }
    }

    @Test
    void outboxFailureRollsBackSubmission() {
        String name = "fail_" + key.replace("-", "");
        db.execute(
                "ALTER TABLE outbox_events ADD CONSTRAINT "
                        + name
                        + " CHECK (routing_key <> 'evaluation.gateway_compare') NOT VALID");
        try {
            assertThatThrownBy(() -> jobs.submit(request))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(
                            db.queryForObject(
                                    "SELECT count(*) FROM evaluation_jobs WHERE submission_key=?",
                                    Integer.class,
                                    key))
                    .isZero();
        } finally {
            db.execute("ALTER TABLE outbox_events DROP CONSTRAINT " + name);
        }
    }

    @Test
    void runningCancellationAndStaleOwnerWriteAreRejected() {
        var job = jobs.submit(request);
        String event =
                db.queryForObject(
                        "SELECT event_id FROM outbox_events WHERE job_id=?",
                        String.class,
                        job.getJobId());
        var claim = claims.claim(job.getJobId(), event, 0);
        assertThat(claim).isNotNull();
        assertThat(jobs.cancel(job.getJobId()).getStatus()).isEqualTo("CANCEL_REQUESTED");

        claims.fail(job.getJobId(), claim.getToken(), "cancelled", null, false);

        assertThat(jobs.get(job.getJobId()).getStatus()).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> claims.renew(job.getJobId(), claim.getToken()))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void reportCommitIsIdempotentAfterLostAck() {
        var job = jobs.submit(request);
        String event =
                db.queryForObject(
                        "SELECT event_id FROM outbox_events WHERE job_id=?",
                        String.class,
                        job.getJobId());
        var claim = claims.claim(job.getJobId(), event, 0);
        claims.progress(
                job.getJobId(),
                claim.getToken(),
                new EvaluationLeaseService.Observation(
                        "conversation-1",
                        1,
                        "ANSWER",
                        "session-1",
                        "req-1",
                        "ok",
                        java.util.List.of(),
                        null,
                        "none",
                        1L,
                        5,
                        null,
                        null,
                        null,
                        "ANSWER",
                        null,
                        0,
                        "ok"));
        var summary =
                new EvaluationLeaseService.Summary(
                        "unavailable",
                        1,
                        1,
                        1.0,
                        1.0,
                        Map.of("ANSWER", Map.of("ANSWER", 1)),
                        "fake",
                        0L,
                        null,
                        null,
                        null,
                        0,
                        0,
                        0,
                        0,
                        0);

        claims.complete(job.getJobId(), claim.getToken(), summary);

        assertThat(jobs.get(job.getJobId()).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(claims.claim(job.getJobId(), event, 0)).isNull();
        assertThat(
                        db.queryForObject(
                                "SELECT count(*) FROM evaluation_reports WHERE job_id=?",
                                Integer.class,
                                job.getJobId()))
                .isOne();
    }

    @Test
    void compareOnlyAlignedRunsAndWithholdPrivateConfiguration() {
        var first = jobs.submit(request);
        assertThat(jobs.recent()).anyMatch(j -> j.getJobId().equals(first.getJobId()));
        assertThat(first.getConfig()).doesNotContainKeys("runtime", "manifest");
        assertThat(first.getComparisonKey()).hasSize(64);
        assertThatThrownBy(
                        () ->
                                jobs.submit(
                                        new CreateEvaluationRequest(
                                                "gateway_compare",
                                                Map.of("dataset", "seed", "profile", "no_context"),
                                                key)))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void exhaustedRetriesEmitOneDeadLetterAndFenceExpiredOwners() {
        String id = jobs.submit(request).getJobId();
        for (int i = 0; i <= 3; i++) {
            String event =
                    db.queryForObject(
                            "SELECT event_id FROM outbox_events WHERE job_id=? AND generation=?",
                            String.class,
                            id,
                            i);
            if (i > 0)
                db.update(
                        "UPDATE evaluation_jobs SET status='QUEUED',next_attempt_at=NULL WHERE job_id=?",
                        id);
            var claim = claims.claim(id, event, i);
            claims.fail(id, claim.getToken(), "timeout", null, true);
            assertThatThrownBy(() -> claims.renew(id, claim.getToken()))
                    .isInstanceOf(ResponseStatusException.class);
        }
        assertThat(jobs.get(id).getStatus()).isEqualTo("FAILED");
        assertThat(jobs.get(id).getRetryCount()).isEqualTo(3);
        assertThat(
                        db.queryForObject(
                                "SELECT count(*) FROM outbox_events WHERE job_id=? AND routing_key='evaluation.dead'",
                                Integer.class,
                                id))
                .isOne();
    }
}
