package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.EvaluationLeaseService.Observation;
import com.modelpatchbay.business.evaluation.EvaluationLeaseService.Summary;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

/** Called after lease validation, inside the owning job transaction. */
@Component
@RequiredArgsConstructor
final class EvaluationResultWriter {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    private enum QualityGate {
        PASS,
        FAIL,
        UNAVAILABLE
    }

    private static final Set<String> QUALITY_GATES =
            Arrays.stream(QualityGate.values())
                    .map(gate -> gate.name().toLowerCase(Locale.ROOT))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());

    void recordProgress(String id, Observation row) {
        db.update(
                """
                INSERT INTO evaluation_results(job_id,conversation_id,turn_id,observation)
                VALUES (?,?,?,?::jsonb)
                ON CONFLICT(job_id,conversation_id,turn_id) DO UPDATE
                SET observation=evaluation_results.observation ||
                  jsonb_build_object('replayMs', excluded.observation->'replayMs')
                """,
                id,
                row.getConversation(),
                row.getTurn(),
                json.writeValueAsString(row));
        db.update(
                """
                UPDATE evaluation_jobs SET progress=jsonb_build_object('turns',
                    (SELECT count(*) FROM evaluation_results WHERE job_id=?)), updated_at=now()
                WHERE job_id=?
                """,
                id,
                id);
    }

    boolean saveReport(String id, Summary report) {
        if (report == null
                || report.getTurnCount() < 1
                || report.getConfusion() == null
                || !QUALITY_GATES.contains(report.getQualityGate())) return false;
        int inserted =
                db.update(
                        """
                INSERT INTO evaluation_reports(job_id,schema_version,report)
                SELECT ?,1,?::jsonb || jsonb_build_object('schema_version',1,'run_id',j.run_id,
                    'observations',jsonb_agg(observation ORDER BY conversation_id,turn_id),
                    'cost_complete',count(observation->>'micros')=count(*),
                    'known_micros',sum((observation->>'micros')::bigint),
                    'unknown_turns',count(*)-count(observation->>'micros'),
                    'latency_p95_ms',percentile_disc(0.95) WITHIN GROUP
                        (ORDER BY (observation->>'latency')::integer))
                FROM evaluation_results r JOIN evaluation_jobs j USING(job_id)
                WHERE job_id=? GROUP BY j.run_id HAVING count(*)=?
                """,
                        id,
                        json.writeValueAsString(report),
                        id,
                        report.getTurnCount());
        return inserted == 1;
    }
}
