package com.modelpatchbay.business.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import com.modelpatchbay.business.conversation.application.TurnService;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.RequestHash;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=${BUSINESS_TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "BUSINESS_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class GuardrailRecoveryTest {

    private static final String CARD = "4111111111111111";
    private static final String CARD_FAQ = "会员自动续费怎么关闭？ " + CARD;
    private static final String SAFE_FAQ = "会员自动续费怎么关闭？";
    private static final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
    private static HttpServer gateway;

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TurnMapper turns;
    @Autowired TurnService service;
    private final HttpClient client = HttpClient.newHttpClient();
    private String session;

    @DynamicPropertySource
    static void startGateway(DynamicPropertyRegistry registry) throws IOException {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(body);
                boolean blocked = body.contains(CARD);
                exchange.getResponseHeaders().add("X-Request-ID", "trace-" + requests.size());
                boolean stream = !blocked && "text/event-stream".equals(exchange.getRequestHeaders().getFirst("Accept"));
                exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
                String response = blocked ? """
                        {"detail":"guardrail_payment_card"}
                        """ : """
                        {"choices":[{"message":{"content":"answer"}}],"metadata":{"request_id":"ok"}}
                        """;
                if (stream) {
                    response = """
                            event: delta
                            data: {"content":"answer"}

                            event: done
                            data: {"incomplete":false,"request_id":"ok"}

                            """;
                }
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(blocked ? 422 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        gateway.start();
        registry.add("model-patchbay.gateway.base-url", () -> "http://127.0.0.1:" + gateway.getAddress().getPort());
    }

    @AfterAll
    static void stopGateway() {
        if (gateway != null) {
            gateway.stop(0);
        }
    }

    @BeforeEach
    void createSession() throws Exception {
        requests.clear();
        session = json.readTree(post("", Map.of()).body()).at("/data/sessionId").asString();
    }

    @AfterEach
    void cleanup() {
        client.close();
        jdbc.update("DELETE FROM ticket_events WHERE ticket_id IN (SELECT id FROM tickets WHERE session_id=?)", session);
        jdbc.update("DELETE FROM tickets WHERE session_id=?", session);
        jdbc.update("DELETE FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)", session);
        jdbc.update("DELETE FROM handoffs WHERE session_id=?", session);
        jdbc.update("DELETE FROM messages WHERE session_id = ?", session);
        jdbc.update("DELETE FROM turns WHERE session_id = ?", session);
        jdbc.update("DELETE FROM sessions WHERE id = ?", session);
    }

    // M7/M9: the committed JSON is the source of truth across both transports.
    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void crossProtocolReplayPreservesTheCommittedTurnAndSideEffects(String firstPath) throws Exception {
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
            assertThat(json.readTree(turnState(turn).body()).at("/data/response")).isEqualTo(snapshot);
            for (var body : java.util.List.of(first.body(), replay.body())) {
                if (body.startsWith("event:")) {
                    assertThat(body).containsOnlyOnce("event:done").doesNotContain("event:error");
                    var done = body.lines().filter(line -> line.startsWith("data:"))
                            .reduce((a, b) -> b).orElseThrow();
                    assertThat(json.readTree(done.substring(5)).get("response")).isEqualTo(snapshot);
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
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets WHERE session_id=?", Integer.class, session))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session))
                .isEqualTo(1);
    }

    @Test
    void sessionQueryUsesContainerManagedServices() throws Exception {
        assertThat(send("/messages", 1, "订单 FS123456 申请退款", "draft").statusCode()).isEqualTo(200);
        var request = HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + port + "/api/sessions/" + session)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        var view = json.readTree(response.body()).get("data");
        assertThat(view.get("sessionId").asString()).isEqualTo(session);
        assertThat(view.get("ticketCount").asInt()).isEqualTo(1);
        assertThat(view.get("messages").size()).isEqualTo(2);
        assertThat(view.at("/ticketFields/order_id").asString()).isEqualTo("FS123456");
    }

    @Test
    void ordinaryRejectionKeepsGatewayCodeAndTrace() throws Exception {
        var response = send("/messages", 1, CARD_FAQ, "original");
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("guardrail_payment_card");
        assertThat(response.body()).contains("请删除银行卡号后重试").doesNotContain(CARD);
        assertThat(response.headers().firstValue("X-Request-ID")).contains("trace-1");
        assertThat(turns.find(session, 1).getGatewayRequestId()).isEqualTo("trace-1");
    }

    @Test
    void retryKeepsKeyAndEditReplacesHistoryBeforeReplay() throws Exception {
        assertThat(send("/messages", 1, CARD_FAQ, "original").statusCode()).isEqualTo(422);
        var first = turns.find(session, 1);
        assertThat(send("/messages", 2, "skip", "skip").statusCode()).isEqualTo(409);
        assertThat(send("/messages", 1, CARD_FAQ, "different").statusCode()).isEqualTo(422);
        var retried = turns.find(session, 1);
        assertThat(retried.getClaimToken()).isNotEqualTo(first.getClaimToken());
        assertThat(retried.getGatewayRequestId()).isEqualTo("trace-2");
        assertThat(retried.getIdempotencyKey()).isEqualTo("original");
        String originalGatewayKey = gatewayKey(requests.remove());
        assertThat(gatewayKey(requests.remove())).isEqualTo(originalGatewayKey);

        var success = send("/messages", 1, SAFE_FAQ, "edited");
        assertThat(success.statusCode()).isEqualTo(200);
        assertThat(success.body()).contains("answer");
        var completed = turns.find(session, 1);
        assertThat(completed.getRequestHash()).isEqualTo(RequestHash.sha256("v2:message:1:" + SAFE_FAQ));
        assertThat(completed.getIdempotencyKey()).isEqualTo("edited");
        assertThat(completed.getFailureCode()).isNull();
        String corrected = requests.remove();
        assertThat(corrected).contains(SAFE_FAQ).doesNotContain(CARD);
        assertThat(gatewayKey(corrected)).isNotEqualTo(originalGatewayKey);
        assertThat(send("/messages", 1, SAFE_FAQ, "edited").body()).isEqualTo(success.body());
        assertThat(send("/messages", 1, CARD_FAQ, "original").statusCode()).isEqualTo(409);
        assertThat(requests).isEmpty();
        assertThat(send("/messages", 2, "PDF下载", "next").statusCode()).isEqualTo(200);
        assertThat(requests.remove()).contains(SAFE_FAQ, "PDF下载").doesNotContain(CARD);
    }

    @Test
    void onlyOneEditWinsAndLateFailureCannotOverwriteNewClaim() throws Exception {
        assertThat(send("/messages", 1, CARD_FAQ, "original").statusCode()).isEqualTo(422);
        var old = turns.find(session, 1);
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> edit(barrier, "a"));
            var b = executor.submit(() -> edit(barrier, "b"));
            assertThat(java.util.List.of(a.get(), b.get())).containsExactlyInAnyOrder(true, false);
        }
        service.failPaymentCard(old, "late");
        var owner = turns.find(session, 1);
        assertThat(owner.getStatus()).isEqualTo("PROCESSING");
        assertThat(owner.getClaimToken()).isNotEqualTo(old.getClaimToken());
        assertThat(owner.getGatewayRequestId()).isNull();
        assertThat(owner.getFailureCode()).isNull();
        assertThat(jdbc.queryForObject("SELECT content FROM messages WHERE session_id = ?", String.class, session))
                .isEqualTo(owner.getIdempotencyKey());
        service.fail(session, 1, owner.getClaimToken());
        assertThat(send("/messages", 1, "another", "new").statusCode()).isEqualTo(409);
    }

    private boolean edit(CyclicBarrier barrier, String content) throws Exception {
        barrier.await(5, TimeUnit.SECONDS);
        try {
            service.claim(session, 1, content, content);
            return true;
        } catch (BusinessException conflict) {
            assertThat(conflict.getStatus().value()).isEqualTo(409);
            return false;
        }
    }

    @Test
    void streamRejectsOnceAndAllowsCorrectionOnSameTurn() throws Exception {
        String path = "/messages/stream";
        for (int attempt = 1; attempt <= 2; attempt++) {
            var response = send(path, 1, CARD_FAQ, "original");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).containsOnlyOnce("event:error").containsOnlyOnce("event:done")
                    .contains("\"code\":\"guardrail_payment_card\"", "\"message\":\"请删除银行卡号后重试\"",
                            "\"gatewayRequestId\":\"trace-" + attempt + "\"", "\"incomplete\":true")
                    .doesNotContain(CARD, "event:delta");
            assertThat(turns.find(session, 1).getGatewayRequestId()).isEqualTo("trace-" + attempt);
            assertThat(send(path, 2, "skip", "next").statusCode()).isEqualTo(409);
        }
        requests.clear();
        var success = send(path, 1, SAFE_FAQ, "edited");
        assertThat(success.body()).contains("event:delta", "answer").containsOnlyOnce("event:done")
                .doesNotContain("event:error");
        assertThat(requests.remove()).contains(SAFE_FAQ).doesNotContain(CARD);
        assertThat(turns.find(session, 1).getIdempotencyKey()).isEqualTo("edited");
        assertThat(send(path, 1, SAFE_FAQ, "edited").body()).contains("answer").doesNotContain("event:delta");
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void completedLocalTicketCannotBlockFollowingSafeFaq(String path) throws Exception {
        var local = send("/messages", 1, "订单 FS123456 申请退款，卡号 " + CARD, "local");
        assertThat(local.statusCode()).isEqualTo(200);
        assertThat(local.body()).contains("DRAFT_TICKET");
        assertThat(requests).isEmpty();
        for (int turn = 2; turn <= 3; turn++) {
            var response = send(path, turn, "会员自动续费怎么关闭？", "safe-" + turn);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("answer").doesNotContain("event:error");
            assertThat(requests.remove()).doesNotContain(CARD).contains("会员自动续费");
        }
        assertThat(jdbc.queryForObject("SELECT content FROM messages WHERE session_id=? AND turn_id=1 AND role='user'",
                String.class, session)).contains(CARD);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void legacyAnsweredHistoryCannotBlockFollowingSafeFaq(String path) throws Exception {
        assertThat(send("/messages", 1, "会员自动续费怎么关闭？", "first").statusCode()).isEqualTo(200);
        requests.clear();
        jdbc.update("UPDATE messages SET content=? WHERE session_id=? AND turn_id=1", CARD, session);
        for (int turn = 2; turn <= 3; turn++) {
            var response = send(path, turn, "会员自动续费怎么关闭？", "safe-" + turn);
            assertThat(response.body()).contains("answer").doesNotContain("event:error");
            assertThat(requests.remove()).doesNotContain(CARD);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void faqEvidenceMatchesOutboundAndIsPreservedOnReplay(String path) throws Exception {
        var first = send(path, 1, "如何申请电子发票？", "faq-first");
        assertThat(first.statusCode()).isEqualTo(200);
        String payload = first.body();
        if (path.endsWith("stream")) {
            payload = payload.lines().filter(line -> line.startsWith("data:") && line.contains("response"))
                    .findFirst().orElseThrow().substring(5).trim();
        }
        var data = json.readTree(payload).at(path.endsWith("stream") ? "/response" : "/data");
        assertThat(data.get("decisionReason").asString()).isEqualTo("invoice_faq");
        assertThat(data.at("/sources/0/id").asString()).isEqualTo("faq-invoice");
        assertThat(data.at("/sources/0/version").asString()).isEqualTo("2026-12-demo-v1");
        String outbound = requests.remove();
        assertThat(outbound).contains("faq-invoice", data.at("/sources/0/content").asString());
        assertThat(service.replay(turns.find(session, 1)).getSources().getFirst().id()).isEqualTo("faq-invoice");
        var replay = send(path, 1, "如何申请电子发票？", "faq-first");
        assertThat(replay.body()).contains("faq-invoice", "2026-12-demo-v1");
        assertThat(requests).isEmpty();
        var history = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions/" + session))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        var messages = json.readTree(history.body()).at("/data/messages");
        boolean found = false;
        for (var message : messages) {
            if ("assistant".equals(message.get("role").asString())) {
                assertThat(message.at("/sources/0/id").asString()).isEqualTo("faq-invoice");
                found = true;
            }
        }
        assertThat(found).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void missingEvidenceIsExplicitAndHasNoFabricatedSource(String path) throws Exception {
        var response = send(path, 1, "你好", "no-evidence");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"sources\":[]");
        assertThat(response.body()).contains("CLARIFY", "WAITING_USER", "faq_no_evidence");
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void bodyOnlyRetrievalKeepsExpandedDocumentOnBothPaths(String path) throws Exception {
        var response = send(path, 1, "PDF下载", "fulltext");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("faq-invoice-download", "2026-12-demo-v2");
        String outbound = requests.remove();
        assertThat(outbound).contains("faq-invoice-download", "获取 PDF 下载文件");
        var snapshot = service.replay(turns.find(session, 1)).getSources();
        assertThat(snapshot.getFirst().id()).isEqualTo("faq-invoice-download");
        assertThat(send(path, 1, "PDF下载", "fulltext").body()).contains("faq-invoice-download");
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void noEvidenceClarifiesThenHandsOffWithoutCallingGateway(String path) throws Exception {
        var first = send(path, 1, "星际旅行办理咨询", "miss-1");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).contains("CLARIFY", "WAITING_USER", "faq_no_evidence", "补充")
                .contains("\"sources\":[]", "\"gatewayRequestId\":null");
        if (path.endsWith("stream")) assertThat(first.body()).containsOnlyOnce("event:done").doesNotContain("event:delta", "event:error");
        assertThat(send(path, 1, "星际旅行办理咨询", "miss-1").body()).isEqualTo(first.body());
        var second = send(path, 2, "星际旅行办理咨询", "miss-2");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("HANDOFF", "WAITING_HUMAN", "REQUESTED", "faq_no_evidence");
        assertThat(send(path, 2, "星际旅行办理咨询", "miss-2").body()).isEqualTo(second.body());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)", Integer.class, session)).isEqualTo(1);
        assertThat(send(path, 3, "PDF下载", "after-handoff").statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT actor FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)", String.class, session)).isEqualTo("system");
        assertThat(requests).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM turns WHERE session_id=?", Integer.class, session)).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void matchingEvidenceAndOtherBusinessClarificationsResetMissSequence(String path) throws Exception {
        assertThat(send(path, 1, "星际旅行办理咨询", "one").body()).contains("CLARIFY");
        assertThat(send(path, 2, "PDF下载", "hit").body()).contains("ANSWER", "faq-invoice-download");
        assertThat(requests.remove()).contains("faq-invoice-download");
        assertThat(send(path, 3, "星际旅行办理咨询", "two").body()).contains("CLARIFY", "WAITING_USER");
        assertThat(send(path, 4, "我要退款", "business").body()).contains("CLARIFY").doesNotContain("faq_no_evidence");
        assertThat(send(path, 5, "星际旅行办理咨询", "three").body()).contains("CLARIFY", "WAITING_USER");
        assertThat(requests).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void cardOnlyWithoutEvidenceDoesNotLeaveBusinessService(String path) throws Exception {
        var response = send(path, 1, CARD, "local-card");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("CLARIFY", "faq_no_evidence").doesNotContain(CARD);
        assertThat(requests).isEmpty();
        assertThat(send(path, 2, SAFE_FAQ, "safe-next").body()).contains("ANSWER");
        assertThat(requests.remove()).contains(SAFE_FAQ).doesNotContain(CARD);
    }

    @Test
    void ordinaryAndStreamShareMissStateAndConcurrentHandoffHasOneEvent() throws Exception {
        assertThat(send("/messages", 1, "星际旅行办理咨询", "first").body()).contains("CLARIFY");
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return send("/messages/stream", 2, "星际旅行办理咨询", "same"); });
            var second = executor.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return send("/messages", 2, "星际旅行办理咨询", "same"); });
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertThat(java.util.List.of(a.statusCode(), b.statusCode())).allMatch(code -> code == 200 || code == 409).contains(200);
        }
        assertThat(send("/messages", 2, "星际旅行办理咨询", "same").body()).contains("HANDOFF");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session)).isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    @Test
    void manualHandoffUsesUserActorAndTurnQueryReturnsOnlyCommittedResult() throws Exception {
        assertThat(send("/messages/stream", 1, "星际旅行办理咨询", "first").body()).contains("CLARIFY");
        var state = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions/" + session + "/turns/1")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(state.statusCode()).isEqualTo(200);
        assertThat(state.body()).contains("COMPLETED", "faq_no_evidence");
        var handoff = post("/" + session + "/handoff", Map.of("turnId", 2, "reason", "用户请求", "idempotencyKey", "manual"));
        assertThat(handoff.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT actor FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)", String.class, session)).isEqualTo("user");
    }

    @Test
    void automaticHandoffPersistenceRollsBackAndSameTextCanRetry() throws Exception {
        assertThat(send("/messages/stream", 1, "星际旅行办理咨询", "first").body()).contains("CLARIFY");
        String constraint = "fail_handoff_" + session.replace("-", "");
        jdbc.execute("ALTER TABLE handoffs ADD CONSTRAINT " + constraint + " CHECK (session_id <> '" + session + "')");
        try {
            var failed = send("/messages", 2, "星际旅行办理咨询", "retry");
            assertThat(failed.statusCode()).isEqualTo(500);
            assertThat(turns.find(session, 2).getStatus()).isEqualTo("FAILED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE session_id=? AND turn_id=2 AND role='assistant'", Integer.class, session)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE handoffs DROP CONSTRAINT " + constraint);
        }
        var retry = send("/messages/stream", 2, "星际旅行办理咨询", "retry");
        assertThat(retry.body()).contains("HANDOFF", "faq_no_evidence").doesNotContain("event:error");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session)).isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    private HttpResponse<String> turnState(int turn) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions/" + session + "/turns/" + turn))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void turnRecoveryExposesOnlyCommittedResponseAndKnownFailureCode() throws Exception {
        assertThat(turnState(1).body()).contains("NOT_FOUND", "\"response\":null");
        var claim = service.claim(session, 1, "key", SAFE_FAQ);
        assertThat(turnState(1).body()).contains("PROCESSING", "\"response\":null", "\"failureCode\":null");
        service.failPaymentCard(claim.getTurn(), "trace-rejected");
        assertThat(turnState(1).body()).contains("FAILED", "guardrail_payment_card", "\"response\":null");
        var retry = service.claim(session, 1, "key", SAFE_FAQ);
        service.fail(session, 1, retry.getTurn().getClaimToken());
        assertThat(turnState(1).body()).contains("FAILED", "\"failureCode\":null");
    }

    @Test
    void manualAndAutomaticHandoffRaceHasOneAuditedWinner() throws Exception {
        assertThat(send("/messages", 1, "星际旅行办理咨询", "first").body()).contains("CLARIFY");
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var automatic = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return send("/messages/stream", 2, "星际旅行办理咨询", "auto");
            });
            var manual = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return post("/" + session + "/handoff", Map.of("turnId", 2, "reason", "用户请求", "idempotencyKey", "manual"));
            });
            var a = automatic.get(10, TimeUnit.SECONDS);
            var b = manual.get(10, TimeUnit.SECONDS);
            assertThat(java.util.List.of(a.statusCode(), b.statusCode())).containsExactlyInAnyOrder(200, 409);
            String expectedActor = a.statusCode() == 200 ? "system" : "user";
            assertThat(jdbc.queryForObject("SELECT actor FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)", String.class, session)).isEqualTo(expectedActor);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session)).isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void naturalInvoiceQuestionsReachTheExpandedKnowledgeBase(String path) throws Exception {
        assertThat(send(path, 1, "电子发票下载在哪里", "download").body())
                .contains("ANSWER", "faq-invoice-download");
        assertThat(send(path, 2, "发票抬头写错了", "correction").body())
                .contains("ANSWER", "faq-invoice-correction");
    }

    @Test
    void legacyHandoffReplaysStoredZeroEvenWithAnExistingTicket() throws Exception {
        assertThat(send("/messages", 1, "订单 FS123456 申请退款", "draft").statusCode()).isEqualTo(200);
        var request = Map.<String, Object>of("turnId", 2, "reason", "abc");
        String path = "/" + session + "/handoff";
        assertThat(post(path, request).statusCode()).isEqualTo(200);
        // Pre-v2 handoffs stored zero regardless of the total at the time.
        assertThat(jdbc.update("""
                UPDATE turns SET request_hash = ?,
                    response_json = jsonb_set(response_json::jsonb, '{ticketCount}', '0')::text
                WHERE session_id = ? AND turn_id = 2
                """, RequestHash.sha256("2:handoff:abc"), session)).isEqualTo(1);
        var replay = post(path, request);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body()).at("/data/ticketCount").asString()).isEqualTo("0");
        assertThat(json.readTree(turnState(2).body()).at("/data/response/ticketCount").asString()).isEqualTo("0");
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
        var request = Map.<String, Object>of("turnId", 2, "reason", "abc", "idempotencyKey", "manual");
        var first = post("/" + session + "/handoff", request);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(json.readTree(first.body()).at("/data/ticketCount").asInt()).isEqualTo(1);
        assertThat(post("/" + session + "/handoff", request).body()).isEqualTo(first.body());
        assertThat(json.readTree(turnState(2).body()).at("/data/response/ticketCount").asInt()).isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualHandoffAndMessageNeverShareAnOperation(boolean manualFirst) throws Exception {
        String path = "/" + session + "/handoff";
        var request = Map.<String, Object>of("turnId", 1, "reason", "abc", "idempotencyKey", "same");
        var first = manualFirst ? post(path, request) : send("/messages", 1, "handoff:abc", "same");
        assertThat(first.statusCode()).isEqualTo(200);
        for (boolean legacy : new boolean[]{false, true}) {
            if (legacy) {
                jdbc.update("UPDATE turns SET request_hash=? WHERE session_id=? AND turn_id=1",
                        RequestHash.sha256("1:handoff:abc"), session);
            }
            var conflict = manualFirst ? send("/messages/stream", 1, "handoff:abc", "same") : post(path, request);
            assertThat(conflict.statusCode()).isEqualTo(409);
            var replay = manualFirst ? post(path, request) : send("/messages", 1, "handoff:abc", "same");
            assertThat(replay.body()).isEqualTo(first.body());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM handoffs WHERE session_id=?", Integer.class, session))
                .isEqualTo(manualFirst ? 1 : 0);
        assertThat(requests).isEmpty();
    }

    @Test
    void legacyCardRejectionCanRetryAndCorrectWithoutLosingTheKey() throws Exception {
        assertThat(send("/messages", 1, CARD_FAQ, "initial").statusCode()).isEqualTo(422);
        String hash = RequestHash.sha256("1:" + CARD_FAQ);
        jdbc.update("UPDATE turns SET request_hash=? WHERE session_id=?", hash, session);
        assertThat(send("/messages", 1, CARD_FAQ, "retry").statusCode()).isEqualTo(422);
        assertThat(turns.find(session, 1).getRequestHash()).isEqualTo(hash);
        String retriedKey = gatewayKey(requests.remove());
        assertThat(gatewayKey(requests.remove())).isEqualTo(retriedKey);
        assertThat(send("/messages/stream", 1, SAFE_FAQ, "edit").body()).contains("event:done", "ANSWER");
        assertThat(requests.remove()).doesNotContain(CARD);
        assertThat(send("/messages", 1, SAFE_FAQ, "edit").body()).contains("ANSWER");
        assertThat(requests).isEmpty();
    }

    // Roadmap 1: concurrent delivery and a lost create response must converge.
    @Test
    void evaluationSessionIsStableAcrossConcurrentRetries() throws Exception {
        String key = RequestHash.sha256(session);
        var input = Map.<String, Object>of("idempotencyKey", key, "inputHash", "a".repeat(64));
        var barrier = new CyclicBarrier(2);
        java.util.concurrent.Callable<String> create = () -> {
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
                var turn = Map.<String, Object>of("turnId", 1, "content", SAFE_FAQ, "idempotencyKey", key);
                var response = post("/" + id + "/messages", turn);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(json.readTree(post("", input).body()).at("/data/sessionId").asString()).isEqualTo(id);
                assertThat(post("/" + id + "/messages", turn).body()).isEqualTo(response.body());
                assertThat(requests).hasSize(1);
                assertThat(post("", Map.of("idempotencyKey", key, "inputHash", "b".repeat(64)))
                        .statusCode()).isEqualTo(409);
                assertThat(post("", Map.of("idempotencyKey", key)).statusCode()).isEqualTo(400);
            } finally {
                jdbc.update("DELETE FROM messages WHERE session_id=?", id);
                jdbc.update("DELETE FROM turns WHERE session_id=?", id);
                jdbc.update("DELETE FROM sessions WHERE id IN (?, ?)", id, second.get());
            }
        }
    }

    private String gatewayKey(String body) {
        return json.readTree(body).at("/metadata/idempotency_key").asString();
    }

    private HttpResponse<String> send(String path, int turn, String content, String key) throws Exception {
        return post("/" + session + path, Map.of("turnId", turn, "content", content, "idempotencyKey", key));
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions" + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
