package com.modelpatchbay.business.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** Frozen shapes from eval/worker.py, including mixed spelling at the HTTP boundary. */
class EvaluationWorkerContractTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void claimAndProgressKeepWorkerKeys() {
        roundTrip(
                """
            {"event_id":"event-1","generation":2}
            """,
                EvaluationWorkerController.Event.class);
        roundTrip(
                """
            {"token":"test","number":1,"runId":"r","type":"gateway_compare","config":{}}
            """,
                EvaluationLeaseService.Claim.class);
        roundTrip(
                """
            {"conversation":"s","turn":2,"replayMs":10,"businessTrace":"t","evidenceHit":true}
            """,
                EvaluationLeaseService.Observation.class);
    }

    @Test
    void summaryUsesSnakeCaseEvenForAbbreviations() {
        roundTrip(
                """
            {"quality_gate":"pass","n_conversations":2,"n_turns":4,"turn_accuracy":1.0,
             "accuracy":1.0,"ticket_false":0,"handoff_false":0,"handoff_missed":0,"provider_mode":"fake","field_f1":0.85,"ticket_missed":1,"reserved_micros":0}
            """,
                EvaluationLeaseService.Summary.class);
    }

    private void roundTrip(String body, Class<?> type) {
        var expected = json.readTree(body);
        var actual = json.readTree(json.writeValueAsString(json.readValue(body, type)));
        assertThat(actual.propertyNames()).doesNotContain(
                "NTurns", "NConversations", "turnCount", "conversationCount", "eventId");
        for (var key : expected.propertyNames()) {
            assertThat(actual.get(key)).as(key).isEqualTo(expected.get(key));
        }
    }
}
