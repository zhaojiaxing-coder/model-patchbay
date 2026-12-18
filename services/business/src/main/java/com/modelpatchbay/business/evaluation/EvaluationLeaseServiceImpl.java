package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.model.ClaimedJobRow;
import com.modelpatchbay.business.evaluation.model.ExpiredJobRow;
import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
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

    private final EvaluationMapper evalMapper;
    private final ObjectMapper json;

    @Override
    public Claim claim(String id, String event, int generation) {
        ClaimedJobRow row = evalMapper.claimJob(id, generation, event);
        if (row == null) {
            return null;
        }
        return new Claim(
                row.getClaimToken(),
                row.getClaimNo(),
                row.getRunId(),
                row.getJobType(),
                json.readTree(row.getFrozenConfig()));
    }

    private static ResponseStatusException lost() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "claim lost");
    }

    @Override
    public String renew(String id, String token) {
        String status = evalMapper.renewJobLease(id, token);
        if (status == null) {
            throw lost();
        }
        return status;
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
        evalMapper.finishJob(status.name(), reason, request, id);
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
        int retries = evalMapper.getRetryCount(id);
        boolean retry = retryable && retries < RETRY_SECONDS.size();
        if (retry) {
            int delay = RETRY_SECONDS.get(retries);
            evalMapper.scheduleJobRetry(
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
        evalMapper.enqueueJobOutboxEvent(
                event,
                dead ? "evaluation.failed" : "evaluation.requested",
                dead ? "evaluation.dead" : "evaluation.retry",
                id);
    }

    @Override
    public void resume(String id, String request) {
        if (evalMapper.resumeBlockedJob(id, request) != 1) throw lost();
        enqueueRetryOrFailure(id, false);
    }

    @Scheduled(fixedDelay = 2000)
    @Transactional
    @Override
    public void reap() {
        for (ExpiredJobRow row : evalMapper.listExpiredJobsForUpdate()) {
            String id = row.getJobId();
            if (JobStatus.CANCEL_REQUESTED.name().equals(row.getStatus()))
                end(id, JobStatus.CANCELLED, "owner_expired", null);
            else retryOrFail(id, "owner_expired", null, true);
        }
    }

    @Override
    public List<Map<String, Object>> suspended() {
        return evalMapper.listSuspendedOutboxEvents();
    }

    @Override
    public void retry(String event) {
        if (evalMapper.retrySuspendedOutboxEvent(event) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
