package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

@Component
final class EvaluationMetrics {
    EvaluationMetrics(MeterRegistry meters, EvaluationMapper evalMapper) {
        Gauge.builder(
                        "patchbay.outbox.oldest.seconds",
                        evalMapper::oldestPendingOutboxSeconds)
                .register(meters);
        Gauge.builder("patchbay.outbox.suspended", evalMapper::countSuspendedOutboxEvents)
                .register(meters);
        Gauge.builder(
                        "patchbay.evaluation.queued.seconds",
                        evalMapper::oldestQueuedEvaluationSeconds)
                .register(meters);
    }
}
