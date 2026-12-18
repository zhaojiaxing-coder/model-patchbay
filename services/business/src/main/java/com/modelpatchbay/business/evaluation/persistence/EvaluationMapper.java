package com.modelpatchbay.business.evaluation.persistence;

import com.modelpatchbay.business.evaluation.model.ClaimedJobRow;
import com.modelpatchbay.business.evaluation.model.EvaluationJobRecord;
import com.modelpatchbay.business.evaluation.model.ExpiredJobRow;
import com.modelpatchbay.business.evaluation.model.KnowledgeSnapshotRow;
import com.modelpatchbay.business.evaluation.model.OutboxTakenEvent;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

@Mapper
public interface EvaluationMapper {

    // --- JobReader ---

    @Select("SELECT * FROM evaluation_jobs ORDER BY created_at DESC LIMIT 50")
    List<EvaluationJobRecord> listRecentJobs();

    @Select("SELECT report::text FROM evaluation_reports WHERE job_id = #{jobId}")
    String findReportJson(@Param("jobId") String jobId);

    @Select("SELECT * FROM evaluation_jobs WHERE submission_key = #{submissionKey}")
    EvaluationJobRecord findJobBySubmissionKey(@Param("submissionKey") String submissionKey);

    @Select("SELECT * FROM evaluation_jobs WHERE job_id = #{jobId}")
    EvaluationJobRecord findJobById(@Param("jobId") String jobId);

    // --- EvaluationServiceImpl ---

    @Insert("""
            INSERT INTO evaluation_jobs (
                job_id, run_id, submission_key, job_type, request_fingerprint,
                frozen_config, status
            )
            VALUES (
                #{jobId}, #{runId}, #{submissionKey}, #{jobType}, #{fingerprint},
                #{frozenConfig}::jsonb, 'QUEUED'
            )
            ON CONFLICT (submission_key) DO NOTHING
            """)
    int insertJobIfAbsent(
            @Param("jobId") String jobId,
            @Param("runId") String runId,
            @Param("submissionKey") String submissionKey,
            @Param("jobType") String jobType,
            @Param("fingerprint") String fingerprint,
            @Param("frozenConfig") String frozenConfig);

    @Insert("""
            INSERT INTO outbox_events (
                event_id, job_id, generation, event_type, routing_key, payload
            )
            VALUES (
                #{eventId}, #{jobId}, 0, 'evaluation.requested', #{routingKey}, #{payload}::jsonb
            )
            """)
    int insertRequestedOutboxEvent(
            @Param("eventId") String eventId,
            @Param("jobId") String jobId,
            @Param("routingKey") String routingKey,
            @Param("payload") String payload);

    @Update("""
            UPDATE evaluation_jobs
            SET status = CASE
                    WHEN status = 'QUEUED' OR status = 'RETRY_WAIT' THEN 'CANCELLED'
                    ELSE 'CANCEL_REQUESTED'
                END,
                next_attempt_at = NULL,
                updated_at = now()
            WHERE job_id = #{jobId} AND status IN ('QUEUED', 'RETRY_WAIT', 'RUNNING')
            """)
    int cancelJob(@Param("jobId") String jobId);

    // --- EvaluationOutboxRelay ---

    @Select("""
            WITH candidate AS (
                SELECT event_id
                FROM outbox_events
                WHERE published_at IS NULL
                  AND suspended_at IS NULL
                  AND available_at <= now()
                  AND (lease_until IS NULL OR lease_until < now())
                ORDER BY available_at
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            UPDATE outbox_events e
            SET lease_until = now() + interval '30 seconds',
                publish_token = gen_random_uuid(),
                publish_attempts = publish_attempts + 1
            FROM candidate c
            WHERE e.event_id = c.event_id
            RETURNING e.event_id,
                      job_id,
                      generation,
                      routing_key,
                      payload::text AS payload_text,
                      publish_token::text AS publish_token,
                      publish_attempts
            """)
    OutboxTakenEvent takeOutboxEvent();

    @Update("""
            UPDATE evaluation_jobs
            SET status = 'QUEUED', updated_at = now(), next_attempt_at = NULL
            WHERE job_id = #{jobId}
              AND generation = #{generation}
              AND status = 'RETRY_WAIT'
              AND next_attempt_at <= now()
            """)
    int promoteRetryJobToQueued(@Param("jobId") String jobId, @Param("generation") int generation);

    @Update("""
            UPDATE outbox_events
            SET lease_until = NULL,
                publish_token = NULL,
                last_error = #{reason},
                available_at = now() + #{backoffSeconds} * interval '1 second',
                suspended_at = CASE WHEN publish_attempts >= 10 THEN now() END
            WHERE event_id = #{eventId} AND publish_token::text = #{publishToken}
            """)
    int failOutboxPublish(
            @Param("reason") String reason,
            @Param("backoffSeconds") int backoffSeconds,
            @Param("eventId") String eventId,
            @Param("publishToken") String publishToken);

    @Update("""
            UPDATE outbox_events
            SET published_at = now(), lease_until = NULL, publish_token = NULL, last_error = NULL
            WHERE event_id = #{eventId} AND publish_token::text = #{publishToken}
            """)
    int markOutboxPublished(
            @Param("eventId") String eventId, @Param("publishToken") String publishToken);

    // --- EvaluationLeaseServiceImpl ---

    @Select("""
            UPDATE evaluation_jobs j
            SET status = 'RUNNING',
                claim_no = claim_no + 1,
                claim_token = gen_random_uuid(),
                lease_until = clock_timestamp() + interval '60 seconds',
                updated_at = now(),
                next_attempt_at = NULL
            WHERE job_id = #{jobId}
              AND status = 'QUEUED'
              AND generation = #{generation}
              AND EXISTS (
                  SELECT FROM outbox_events e
                  WHERE e.event_id = #{eventId}
                    AND e.job_id = j.job_id
                    AND e.generation = j.generation
                    AND e.event_type = 'evaluation.requested'
              )
            RETURNING claim_token::text AS claim_token,
                      claim_no,
                      run_id,
                      job_type,
                      frozen_config::text AS frozen_config
            """)
    ClaimedJobRow claimJob(
            @Param("jobId") String jobId,
            @Param("generation") int generation,
            @Param("eventId") String eventId);

    @Select("""
            UPDATE evaluation_jobs
            SET lease_until = CASE
                    WHEN status = 'RUNNING' THEN clock_timestamp() + interval '60 seconds'
                    ELSE lease_until
                END
            WHERE job_id = #{jobId}
              AND claim_token::text = #{token}
              AND lease_until > clock_timestamp()
            RETURNING status
            """)
    String renewJobLease(@Param("jobId") String jobId, @Param("token") String token);

    @Update("""
            UPDATE evaluation_jobs
            SET status = #{status},
                last_error_code = #{reason},
                request_id = #{requestId},
                lease_until = NULL,
                claim_token = NULL,
                next_attempt_at = NULL,
                updated_at = now()
            WHERE job_id = #{jobId}
            """)
    int finishJob(
            @Param("status") String status,
            @Param("reason") String reason,
            @Param("requestId") String requestId,
            @Param("jobId") String jobId);

    @Select("SELECT retry_count FROM evaluation_jobs WHERE job_id = #{jobId}")
    int getRetryCount(@Param("jobId") String jobId);

    @Update("""
            UPDATE evaluation_jobs
            SET status = 'RETRY_WAIT',
                generation = generation + 1,
                retry_count = retry_count + 1,
                next_attempt_at = now() + #{delayMillis} * interval '1 millisecond',
                claim_token = NULL,
                lease_until = NULL,
                last_error_code = #{code},
                request_id = #{requestId},
                updated_at = now()
            WHERE job_id = #{jobId}
            """)
    int scheduleJobRetry(
            @Param("delayMillis") long delayMillis,
            @Param("code") String code,
            @Param("requestId") String requestId,
            @Param("jobId") String jobId);

    @Insert("""
            INSERT INTO outbox_events (
                event_id, job_id, generation, event_type, routing_key, payload, available_at
            )
            SELECT #{eventId},
                   job_id,
                   generation,
                   #{eventType},
                   #{routingKey},
                   jsonb_build_object(
                       'job_id', job_id,
                       'event_id', #{eventId}::text,
                       'generation', generation,
                       'contract_version', 1
                   ),
                   coalesce(next_attempt_at, now())
            FROM evaluation_jobs
            WHERE job_id = #{jobId}
            """)
    int enqueueJobOutboxEvent(
            @Param("eventId") String eventId,
            @Param("eventType") String eventType,
            @Param("routingKey") String routingKey,
            @Param("jobId") String jobId);

    @Update("""
            UPDATE evaluation_jobs
            SET status = 'QUEUED', generation = generation + 1, updated_at = now()
            WHERE job_id = #{jobId}
              AND status = 'BLOCKED_RECONCILIATION'
              AND request_id = #{requestId}
            """)
    int resumeBlockedJob(@Param("jobId") String jobId, @Param("requestId") String requestId);

    @Select("""
            SELECT job_id, status
            FROM evaluation_jobs
            WHERE lease_until <= clock_timestamp()
            ORDER BY lease_until
            LIMIT 32
            FOR UPDATE SKIP LOCKED
            """)
    List<ExpiredJobRow> listExpiredJobsForUpdate();

    @Select("""
            SELECT event_id, job_id, last_error, suspended_at
            FROM outbox_events
            WHERE suspended_at IS NOT NULL
            ORDER BY suspended_at
            LIMIT 100
            """)
    List<Map<String, Object>> listSuspendedOutboxEvents();

    @Update("""
            UPDATE outbox_events
            SET suspended_at = NULL,
                available_at = now(),
                publish_attempts = 0,
                last_error = 'manual_retry'
            WHERE event_id = #{eventId} AND suspended_at IS NOT NULL
            """)
    int retrySuspendedOutboxEvent(@Param("eventId") String eventId);

    // --- EvaluationResultWriter ---

    @Insert("""
            INSERT INTO evaluation_results (job_id, conversation_id, turn_id, observation)
            VALUES (#{jobId}, #{conversationId}, #{turnId}, #{observation}::jsonb)
            ON CONFLICT (job_id, conversation_id, turn_id) DO UPDATE
            SET observation = evaluation_results.observation ||
                jsonb_build_object('replayMs', excluded.observation->'replayMs')
            """)
    int upsertEvaluationResult(
            @Param("jobId") String jobId,
            @Param("conversationId") String conversationId,
            @Param("turnId") int turnId,
            @Param("observation") String observation);

    @Update("""
            UPDATE evaluation_jobs
            SET progress = jsonb_build_object(
                    'turns', (SELECT count(*) FROM evaluation_results WHERE job_id = #{jobId})
                ),
                updated_at = now()
            WHERE job_id = #{jobId}
            """)
    int updateJobProgress(@Param("jobId") String jobId);

    @Insert("""
            INSERT INTO evaluation_reports (job_id, schema_version, report)
            SELECT #{jobId},
                   1,
                   #{report}::jsonb || jsonb_build_object(
                       'schema_version', 1,
                       'run_id', j.run_id,
                       'observations', jsonb_agg(observation ORDER BY conversation_id, turn_id),
                       'cost_complete', count(observation->>'micros') = count(*),
                       'known_micros', sum((observation->>'micros')::bigint),
                       'unknown_turns', count(*) - count(observation->>'micros'),
                       'latency_p95_ms', percentile_disc(0.95) WITHIN GROUP
                           (ORDER BY (observation->>'latency')::integer)
                   )
            FROM evaluation_results r
            JOIN evaluation_jobs j USING (job_id)
            WHERE job_id = #{jobId}
            GROUP BY j.run_id
            HAVING count(*) = #{turnCount}
            """)
    int insertEvaluationReport(
            @Param("jobId") String jobId,
            @Param("report") String report,
            @Param("turnCount") int turnCount);

    // --- ReplayKnowledge & EvaluationMetrics ---

    @Select("""
            SELECT version, coalesce((SELECT max(id) FROM kb_publications), 0) AS publication
            FROM kb_active_version
            """)
    KnowledgeSnapshotRow findKnowledgeSnapshot();

    @Select("""
            SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)
            FROM outbox_events
            WHERE published_at IS NULL AND available_at <= now()
            """)
    Double oldestPendingOutboxSeconds();

    @Select("SELECT count(*) FROM outbox_events WHERE suspended_at IS NOT NULL")
    Long countSuspendedOutboxEvents();

    @Select("""
            SELECT coalesce(extract(epoch FROM now() - min(updated_at)), 0)
            FROM evaluation_jobs
            WHERE status = 'QUEUED'
            """)
    Double oldestQueuedEvaluationSeconds();
}
