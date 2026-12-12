package com.modelpatchbay.business.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.modelpatchbay.business.application.TurnService;
import com.modelpatchbay.business.common.BusinessException;
import com.modelpatchbay.business.common.RequestHash;
import com.modelpatchbay.business.infrastructure.session.mapper.TurnMapper;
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
        jdbc.update("DELETE FROM messages WHERE session_id = ?", session);
        jdbc.update("DELETE FROM turns WHERE session_id = ?", session);
        jdbc.update("DELETE FROM sessions WHERE id = ?", session);
    }

    @Test
    void ordinaryRejectionKeepsGatewayCodeAndTrace() throws Exception {
        var response = send("/messages", 1, CARD, "original");
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("guardrail_payment_card");
        assertThat(response.body()).contains("请删除银行卡号后重试").doesNotContain(CARD);
        assertThat(response.headers().firstValue("X-Request-ID")).contains("trace-1");
        assertThat(turns.find(session, 1).getGatewayRequestId()).isEqualTo("trace-1");
    }

    @Test
    void retryKeepsKeyAndEditReplacesHistoryBeforeReplay() throws Exception {
        assertThat(send("/messages", 1, CARD, "original").statusCode()).isEqualTo(422);
        var first = turns.find(session, 1);
        assertThat(send("/messages", 2, "skip", "skip").statusCode()).isEqualTo(409);
        assertThat(send("/messages", 1, CARD, "different").statusCode()).isEqualTo(422);
        var retried = turns.find(session, 1);
        assertThat(retried.getClaimToken()).isNotEqualTo(first.getClaimToken());
        assertThat(retried.getGatewayRequestId()).isEqualTo("trace-2");
        assertThat(retried.getIdempotencyKey()).isEqualTo("original");
        for (int i = 0; i < 2; i++) {
            assertThat(json.readTree(requests.remove()).at("/metadata/idempotency_key").asString())
                    .isEqualTo("original");
        }

        var success = send("/messages", 1, "safe", "edited");
        assertThat(success.statusCode()).isEqualTo(200);
        assertThat(success.body()).contains("answer");
        var completed = turns.find(session, 1);
        assertThat(completed.getRequestHash()).isEqualTo(RequestHash.sha256("1:safe"));
        assertThat(completed.getIdempotencyKey()).isEqualTo("edited");
        assertThat(completed.getFailureCode()).isNull();
        assertThat(requests.remove()).contains("safe", "edited").doesNotContain(CARD);
        assertThat(send("/messages", 1, "safe", "edited").body()).isEqualTo(success.body());
        assertThat(send("/messages", 1, CARD, "original").statusCode()).isEqualTo(409);
        assertThat(requests).isEmpty();
        assertThat(send("/messages", 2, "next", "next").statusCode()).isEqualTo(200);
        assertThat(requests.remove()).contains("safe", "next").doesNotContain(CARD);
    }

    @Test
    void onlyOneEditWinsAndLateFailureCannotOverwriteNewClaim() throws Exception {
        assertThat(send("/messages", 1, CARD, "original").statusCode()).isEqualTo(422);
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
            service.claim(session, 1, content, RequestHash.sha256("1:" + content), content);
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
            var response = send(path, 1, CARD, "original");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).containsOnlyOnce("event:error").containsOnlyOnce("event:done")
                    .contains("\"code\":\"guardrail_payment_card\"", "\"message\":\"请删除银行卡号后重试\"",
                            "\"gatewayRequestId\":\"trace-" + attempt + "\"", "\"incomplete\":true")
                    .doesNotContain(CARD, "event:delta");
            assertThat(turns.find(session, 1).getGatewayRequestId()).isEqualTo("trace-" + attempt);
            assertThat(send(path, 2, "skip", "next").statusCode()).isEqualTo(409);
        }
        requests.clear();
        var success = send(path, 1, "safe", "edited");
        assertThat(success.body()).contains("event:delta", "answer").containsOnlyOnce("event:done")
                .doesNotContain("event:error");
        assertThat(requests.remove()).contains("safe").doesNotContain(CARD);
        assertThat(turns.find(session, 1).getIdempotencyKey()).isEqualTo("edited");
        assertThat(send(path, 1, "safe", "edited").body()).contains("answer").doesNotContain("event:delta");
        assertThat(requests).isEmpty();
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
