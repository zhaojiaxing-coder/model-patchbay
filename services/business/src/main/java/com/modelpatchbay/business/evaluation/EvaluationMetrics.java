package com.modelpatchbay.business.evaluation;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class EvaluationMetrics {
    EvaluationMetrics(MeterRegistry meters, JdbcTemplate db) {
        Gauge.builder("patchbay.outbox.oldest.seconds", () -> db.queryForObject("""
            SELECT coalesce(extract(epoch FROM now()-min(created_at)),0)
            FROM outbox_events WHERE published_at IS NULL AND available_at<=now()
            """, Double.class)).register(meters);
        Gauge.builder("patchbay.outbox.suspended", () -> db.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE suspended_at IS NOT NULL",
                Long.class)).register(meters);
        Gauge.builder("patchbay.evaluation.queued.seconds", () -> db.queryForObject("""
            SELECT coalesce(extract(epoch FROM now()-min(updated_at)),0)
            FROM evaluation_jobs WHERE status='QUEUED'
            """, Double.class)).register(meters);
    }
}
