package com.modelpatchbay.business.evaluation;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Transactional
public class EvaluationLeaseServiceImpl implements EvaluationLeaseService {
    private final EvaluationResultWriter results;
    private static final List<Integer> RETRY_SECONDS = List.of(5, 30, 120);
    private static final int JITTER_MILLIS = 1000;

    private final JdbcTemplate db;
    private final ObjectMapper json;

    @Override
    public Claim claim(String id, String event, int generation) {
        return db.query(
                """
                UPDATE evaluation_jobs j SET status='RUNNING', claim_no=claim_no+1,
                    claim_token=gen_random_uuid(), lease_until=clock_timestamp()+interval '60 seconds',
                    updated_at=now(), next_attempt_at=NULL
                WHERE job_id=? AND status='QUEUED' AND generation=? AND EXISTS (
                    SELECT FROM outbox_events e WHERE e.event_id=? AND e.job_id=j.job_id
                    AND e.generation=j.generation AND e.event_type='evaluation.requested')
                RETURNING claim_token,claim_no,run_id,job_type,frozen_config
                """,
                rs ->
                        rs.next()
                                ? new Claim(
                                        rs.getString(1),
                                        rs.getInt(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        json.readTree(rs.getString(5)))
                                : null,
                id,
                generation,
                event);
    }

    private static ResponseStatusException lost() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "claim lost");
    }

    @Override
    public String renew(String id, String token) {
        return db.query(
                """
                UPDATE evaluation_jobs SET lease_until=CASE WHEN status='RUNNING'
                    THEN clock_timestamp()+interval '60 seconds' ELSE lease_until END
                WHERE job_id=? AND claim_token::text=? AND lease_until>clock_timestamp()
                RETURNING status
                """,
                rs -> {
                    if (!rs.next()) throw lost();
                    return rs.getString(1);
                },
                id,
                token);
    }

    @Override
    public void progress(String id, String token, Observation row) {
        if (!JobStatus.RUNNING.name().equals(renew(id, token))) throw lost();
        results.recordProgress(id, row);
    }

    @Override
    public void complete(String id, String token, Summary report) {
        if (!JobStatus.RUNNING.name().equals(renew(id, token))) {
            end(id, JobStatus.CANCELLED, null, null);
            return;
        }
        if (!results.saveReport(id, report)) throw lost();
        end(id, JobStatus.SUCCEEDED, null, null);
    }

    private void end(String id, JobStatus status, String reason, String request) {
        db.update(
                """
                UPDATE evaluation_jobs SET status=?,last_error_code=?,request_id=?,
                    lease_until=NULL,claim_token=NULL,next_attempt_at=NULL,updated_at=now()
                WHERE job_id=?
                """,
                status.name(),
                reason,
                request,
                id);
    }

    @Override
    public void fail(String id, String token, String code, String request, boolean retryable) {
        String state = renew(id, token);
        if (JobStatus.CANCEL_REQUESTED.name().equals(state)) {
            end(id, JobStatus.CANCELLED, code, request);
        } else if ("reconciliation_required".equals(code)) {
            end(id, JobStatus.BLOCKED_RECONCILIATION, code, request);
        } else {
            retryOrFail(id, code, request, retryable);
        }
    }

    // Caller holds the job row lock. A task retry creates a new event, a relay retry never does.
    private void retryOrFail(String id, String code, String request, boolean retryable) {
        int retries =
                db.queryForObject(
                        "SELECT retry_count FROM evaluation_jobs WHERE job_id=?",
                        Integer.class,
                        id);
        boolean retry = retryable && retries < RETRY_SECONDS.size();
        if (retry) {
            int delay = RETRY_SECONDS.get(retries);
            db.update(
                    """
                    UPDATE evaluation_jobs SET status='RETRY_WAIT',generation=generation+1,
                    retry_count=retry_count+1,next_attempt_at=now()+? * interval '1 millisecond',
                    claim_token=NULL,lease_until=NULL,last_error_code=?,request_id=?,updated_at=now()
                    WHERE job_id=?
                    """,
                    TimeUnit.SECONDS.toMillis(delay)
                            + ThreadLocalRandom.current().nextInt(JITTER_MILLIS),
                    code,
                    request,
                    id);
        } else {
            end(id, JobStatus.FAILED, code, request);
        }
        enqueueRetryOrFailure(id, !retry);
    }

    private void enqueueRetryOrFailure(String id, boolean dead) {
        String event = UUID.randomUUID().toString();
        db.update(
                """
                INSERT INTO outbox_events(event_id,job_id,generation,event_type,routing_key,payload,available_at)
                SELECT ?, job_id,generation,?,?,
                  jsonb_build_object('job_id',job_id,'event_id',?::text,'generation',generation,'contract_version',1),
                  coalesce(next_attempt_at,now()) FROM evaluation_jobs WHERE job_id=?
                """,
                event,
                dead ? "evaluation.failed" : "evaluation.requested",
                dead ? "evaluation.dead" : "evaluation.retry",
                event,
                id);
    }

    @Override
    public void resume(String id, String request) {
        if (db.update(
                        """
                UPDATE evaluation_jobs SET status='QUEUED',generation=generation+1,updated_at=now()
                WHERE job_id=? AND status='BLOCKED_RECONCILIATION' AND request_id=?
                """,
                        id,
                        request)
                != 1) throw lost();
        enqueueRetryOrFailure(id, false);
    }

    @Scheduled(fixedDelay = 2000)
    @Transactional
    @Override
    public void reap() {
        var expired =
                db.queryForList(
                        """
                SELECT job_id,status FROM evaluation_jobs WHERE lease_until<=clock_timestamp()
                ORDER BY lease_until LIMIT 32 FOR UPDATE SKIP LOCKED
                """);
        for (var row : expired) {
            String id = (String) row.get("job_id");
            if (JobStatus.CANCEL_REQUESTED.name().equals(row.get("status")))
                end(id, JobStatus.CANCELLED, "owner_expired", null);
            else retryOrFail(id, "owner_expired", null, true);
        }
    }

    @Override
    public List<Map<String, Object>> suspended() {
        return db.queryForList(
                """
                SELECT event_id,job_id,last_error,suspended_at FROM outbox_events
                WHERE suspended_at IS NOT NULL ORDER BY suspended_at LIMIT 100
                """);
    }

    @Override
    public void retry(String event) {
        if (db.update(
                        """
                UPDATE outbox_events SET suspended_at=NULL,available_at=now(),publish_attempts=0,
                last_error='manual_retry' WHERE event_id=? AND suspended_at IS NOT NULL
                """,
                        event)
                != 1) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
