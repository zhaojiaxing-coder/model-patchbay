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

class MessageReplayHttpTest extends ConversationHttpFixture {

    // M7/M9: the committed JSON is the source of truth across both transports.
    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void crossProtocolReplayPreservesTheCommittedTurnAndSideEffects(String firstPath)
            throws Exception {
        String replayPath = firstPath.endsWith("stream") ? "/messages" : "/messages/stream";
        String[] inputs = {"订单号忘了，申请退款", "订单 FS123456 申请退款", "写诗", SAFE_FAQ, "转人工"};
        String[] actions = {"CLARIFY", "DRAFT_TICKET", "REFUSE", "ANSWER", "HANDOFF"};
        for (int i = 0; i < inputs.length; i++) {
            int turn = i + 1;
            var first = send(firstPath, turn, inputs[i], "key-" + turn);
            var replay = send(replayPath, turn, inputs[i], "key-" + turn);
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(replay.body()).doesNotContain("event:delta");
            var snapshot = json.readTree(turns.find(session, turn).getResponseJson());
            assertThat(snapshot.get("action").asString()).isEqualTo(actions[i]);
            assertThat(json.readTree(turnState(turn).body()).at("/data/response"))
                    .isEqualTo(snapshot);
            for (var body : java.util.List.of(first.body(), replay.body())) {
                if (body.startsWith("event:")) {
                    assertThat(body).containsOnlyOnce("event:done").doesNotContain("event:error");
                    var done =
                            body.lines()
                                    .filter(line -> line.startsWith("data:"))
                                    .reduce((a, b) -> b)
                                    .orElseThrow();
                    assertThat(json.readTree(done.substring(5)).get("response"))
                            .isEqualTo(snapshot);
                } else {
                    assertThat(json.readTree(body).get("data")).isEqualTo(snapshot);
                }
            }
        }
        assertThat(requests).hasSize(1);
        var outbound = json.readTree(requests.remove());
        boolean stream = firstPath.endsWith("stream");
        assertThat(outbound.get("stream").asBoolean()).isEqualTo(stream);
        var metadata = outbound.get("metadata");
        assertThat(metadata.has("idempotency_key")).isEqualTo(!stream);
        if (!stream) {
            assertThat(metadata.get("idempotency_key").asString())
                    .isEqualTo("business:" + RequestHash.sha256(session + ":4:key-4"));
        }
        assertThat(metadata.get("task").asString()).isEqualTo("faq_answer");
        assertThat(metadata.get("scope").asString()).isEqualTo("business");
        assertThat(metadata.get("max_output_tokens").asInt()).isEqualTo(256);
        assertThat(outbound.at("/messages/0/role").asString()).isEqualTo("system");
        assertThat(outbound.toString()).doesNotContain("FS123456");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM tickets WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoffs WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(1);
    }

    @Test
    void sessionQueryUsesContainerManagedServices() throws Exception {
        assertThat(send("/messages", 1, "订单 FS123456 申请退款", "draft").statusCode()).isEqualTo(200);
        var request =
                HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/api/sessions/" + session))
                        .GET()
                        .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        var view = json.readTree(response.body()).get("data");
        assertThat(view.get("sessionId").asString()).isEqualTo(session);
        assertThat(view.get("ticketCount").asInt()).isEqualTo(1);
        assertThat(view.get("messages").size()).isEqualTo(2);
        assertThat(view.at("/ticketFields/order_id").asString()).isEqualTo("FS123456");
    }

    @Test
    void evaluationSessionIsStableAcrossConcurrentRetries() throws Exception {
        String key = RequestHash.sha256(session);
        var input = Map.<String, Object>of("idempotencyKey", key, "inputHash", "a".repeat(64));
        var barrier = new CyclicBarrier(2);
        java.util.concurrent.Callable<String> create =
                () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    var result = post("", input);
                    assertThat(result.statusCode()).isEqualTo(200);
                    return json.readTree(result.body()).at("/data/sessionId").asString();
                };
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(create);
            var second = workers.submit(create);
            String id = first.get();
            try {
                assertThat(second.get()).isEqualTo(id);
                assertThat(id).isNotEqualTo(session);
                var turn =
                        Map.<String, Object>of(
                                "turnId", 1, "content", SAFE_FAQ, "idempotencyKey", key);
                var response = post("/" + id + "/messages", turn);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(json.readTree(post("", input).body()).at("/data/sessionId").asString())
                        .isEqualTo(id);
                assertThat(post("/" + id + "/messages", turn).body()).isEqualTo(response.body());
                assertThat(requests).hasSize(1);
                assertThat(
                                post("", Map.of("idempotencyKey", key, "inputHash", "b".repeat(64)))
                                        .statusCode())
                        .isEqualTo(409);
                assertThat(post("", Map.of("idempotencyKey", key)).statusCode()).isEqualTo(400);
            } finally {
                jdbc.update("DELETE FROM messages WHERE session_id=?", id);
                jdbc.update("DELETE FROM turns WHERE session_id=?", id);
                jdbc.update("DELETE FROM sessions WHERE id IN (?, ?)", id, second.get());
            }
        }
    }
}
