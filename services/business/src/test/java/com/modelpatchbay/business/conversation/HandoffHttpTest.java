package com.modelpatchbay.business.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import com.modelpatchbay.business.shared.RequestHash;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class HandoffHttpTest extends ConversationHttpFixture {

    @Test
    void manualHandoffUsesUserActorAndTurnQueryReturnsOnlyCommittedResult() throws Exception {
        assertThat(send("/messages/stream", 1, "星际旅行办理咨询", "first").body()).contains("CLARIFY");
        var state =
                client.send(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + port
                                                        + "/api/sessions/"
                                                        + session
                                                        + "/turns/1"))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertThat(state.statusCode()).isEqualTo(200);
        assertThat(state.body()).contains("COMPLETED", "faq_no_evidence");
        var handoff =
                post(
                        "/" + session + "/handoff",
                        Map.of("turnId", 2, "reason", "用户请求", "idempotencyKey", "manual"));
        assertThat(handoff.statusCode()).isEqualTo(200);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT actor FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)",
                                String.class,
                                session))
                .isEqualTo("user");
    }

    @Test
    void automaticHandoffPersistenceRollsBackAndSameTextCanRetry() throws Exception {
        assertThat(send("/messages/stream", 1, "星际旅行办理咨询", "first").body()).contains("CLARIFY");
        String constraint = "fail_handoff_" + session.replace("-", "");
        jdbc.execute(
                "ALTER TABLE handoffs ADD CONSTRAINT "
                        + constraint
                        + " CHECK (session_id <> '"
                        + session
                        + "')");
        try {
            var failed = send("/messages", 2, "星际旅行办理咨询", "retry");
            assertThat(failed.statusCode()).isEqualTo(500);
            assertThat(turns.find(session, 2).getStatus()).isEqualTo("FAILED");
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM handoffs WHERE session_id=?",
                                    Integer.class,
                                    session))
                    .isZero();
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM messages WHERE session_id=? AND turn_id=2 AND role='assistant'",
                                    Integer.class,
                                    session))
                    .isZero();
        } finally {
            jdbc.execute("ALTER TABLE handoffs DROP CONSTRAINT " + constraint);
        }
        var retry = send("/messages/stream", 2, "星际旅行办理咨询", "retry");
        assertThat(retry.body())
                .contains("HANDOFF", "faq_no_evidence")
                .doesNotContain("event:error");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoffs WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    @Test
    void turnRecoveryExposesOnlyCommittedResponseAndKnownFailureCode() throws Exception {
        assertThat(turnState(1).body()).contains("NOT_FOUND", "\"response\":null");
        var claim = service.claim(session, 1, "key", SAFE_FAQ);
        assertThat(turnState(1).body())
                .contains("PROCESSING", "\"response\":null", "\"failureCode\":null");
        service.failPaymentCard(claim.getTurn(), "trace-rejected");
        assertThat(turnState(1).body())
                .contains("FAILED", "guardrail_payment_card", "\"response\":null");
        var retry = service.claim(session, 1, "key", SAFE_FAQ);
        service.fail(session, 1, retry.getTurn().getClaimToken());
        assertThat(turnState(1).body()).contains("FAILED", "\"failureCode\":null");
    }

    @Test
    void manualAndAutomaticHandoffRaceHasOneAuditedWinner() throws Exception {
        assertThat(send("/messages", 1, "星际旅行办理咨询", "first").body()).contains("CLARIFY");
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var automatic =
                    executor.submit(
                            () -> {
                                barrier.await(5, TimeUnit.SECONDS);
                                return send("/messages/stream", 2, "星际旅行办理咨询", "auto");
                            });
            var manual =
                    executor.submit(
                            () -> {
                                barrier.await(5, TimeUnit.SECONDS);
                                return post(
                                        "/" + session + "/handoff",
                                        Map.of(
                                                "turnId",
                                                2,
                                                "reason",
                                                "用户请求",
                                                "idempotencyKey",
                                                "manual"));
                            });
            var a = automatic.get(10, TimeUnit.SECONDS);
            var b = manual.get(10, TimeUnit.SECONDS);
            assertThat(java.util.List.of(a.statusCode(), b.statusCode()))
                    .containsExactlyInAnyOrder(200, 409);
            String expectedActor = a.statusCode() == 200 ? "system" : "user";
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT actor FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)",
                                    String.class,
                                    session))
                    .isEqualTo(expectedActor);
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoffs WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    @Test
    void legacyHandoffReplaysStoredZeroEvenWithAnExistingTicket() throws Exception {
        assertThat(send("/messages", 1, "订单 FS123456 申请退款", "draft").statusCode()).isEqualTo(200);
        var request = Map.<String, Object>of("turnId", 2, "reason", "abc");
        String path = "/" + session + "/handoff";
        assertThat(post(path, request).statusCode()).isEqualTo(200);
        // Pre-v2 handoffs stored zero regardless of the total at the time.
        assertThat(
                        jdbc.update(
                                """
                UPDATE turns SET request_hash = ?,
                    response_json = jsonb_set(response_json::jsonb, '{ticketCount}', '0')::text
                WHERE session_id = ? AND turn_id = 2
                """,
                                RequestHash.sha256("2:handoff:abc"),
                                session))
                .isEqualTo(1);
        var replay = post(path, request);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body()).at("/data/ticketCount").asString()).isEqualTo("0");
        assertThat(json.readTree(turnState(2).body()).at("/data/response/ticketCount").asString())
                .isEqualTo("0");
        assertThat(requests).isEmpty();
    }

    @Test
    void missingReasonDoesNotReplayLiteralNull() throws Exception {
        String path = "/" + session + "/handoff";
        assertThat(post(path, Map.of("turnId", 1)).statusCode()).isEqualTo(200);
        assertThat(post(path, Map.of("turnId", 1, "reason", "null")).statusCode()).isEqualTo(409);
    }

    @Test
    void manualHandoffFreezesExistingTicketCountAtCommit() throws Exception {
        assertThat(send("/messages", 1, "订单 FS123456 申请退款", "draft").statusCode()).isEqualTo(200);
        var request =
                Map.<String, Object>of("turnId", 2, "reason", "abc", "idempotencyKey", "manual");
        var first = post("/" + session + "/handoff", request);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(json.readTree(first.body()).at("/data/ticketCount").asInt()).isEqualTo(1);
        assertThat(post("/" + session + "/handoff", request).body()).isEqualTo(first.body());
        assertThat(json.readTree(turnState(2).body()).at("/data/response/ticketCount").asInt())
                .isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualHandoffAndMessageNeverShareAnOperation(boolean manualFirst) throws Exception {
        String path = "/" + session + "/handoff";
        var request =
                Map.<String, Object>of("turnId", 1, "reason", "abc", "idempotencyKey", "same");
        var first = manualFirst ? post(path, request) : send("/messages", 1, "handoff:abc", "same");
        assertThat(first.statusCode()).isEqualTo(200);
        for (boolean legacy : new boolean[] {false, true}) {
            if (legacy) {
                jdbc.update(
                        "UPDATE turns SET request_hash=? WHERE session_id=? AND turn_id=1",
                        RequestHash.sha256("1:handoff:abc"),
                        session);
            }
            var conflict =
                    manualFirst
                            ? send("/messages/stream", 1, "handoff:abc", "same")
                            : post(path, request);
            assertThat(conflict.statusCode()).isEqualTo(409);
            var replay =
                    manualFirst ? post(path, request) : send("/messages", 1, "handoff:abc", "same");
            assertThat(replay.body()).isEqualTo(first.body());
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoffs WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(manualFirst ? 1 : 0);
        assertThat(requests).isEmpty();
    }
}
