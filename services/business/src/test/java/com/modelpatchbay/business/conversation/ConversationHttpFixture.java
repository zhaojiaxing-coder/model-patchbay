package com.modelpatchbay.business.conversation;

import com.modelpatchbay.business.conversation.application.TurnTransactionService;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.ObjectMapper;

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

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=${BUSINESS_TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "BUSINESS_TEST_DB_URL", matches = "jdbc:postgresql:.+")
@ResourceLock("conversation-gateway-requests")
@Import(ConversationHttpFixture.GatewayLifecycle.class)
abstract class ConversationHttpFixture {

    static final String CARD = "4111111111111111";
    static final String CARD_FAQ = "会员自动续费怎么关闭？ " + CARD;
    static final String SAFE_FAQ = "会员自动续费怎么关闭？";
    static final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
    private static HttpServer gateway;

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TurnMapper turns;
    @Autowired TurnTransactionService service;
    final HttpClient client = HttpClient.newHttpClient();
    String session;

    @DynamicPropertySource
    static void startGateway(DynamicPropertyRegistry registry) throws IOException {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext(
                "/v1/chat/completions",
                exchange -> {
                    try (exchange) {
                        String body =
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8);
                        requests.add(body);
                        boolean blocked = body.contains(CARD);
                        exchange.getResponseHeaders()
                                .add("X-Request-ID", "trace-" + requests.size());
                        boolean stream =
                                !blocked
                                        && "text/event-stream"
                                                .equals(
                                                        exchange.getRequestHeaders()
                                                                .getFirst("Accept"));
                        exchange.getResponseHeaders()
                                .add(
                                        "Content-Type",
                                        stream ? "text/event-stream" : "application/json");
                        String response =
                                blocked
                                        ? """
                        {"detail":"guardrail_payment_card"}
                        """
                                        : """
                        {"choices":[{"message":{"content":"answer"}}],"metadata":{"request_id":"ok"}}
                        """;
                        if (stream) {
                            response =
                                    """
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
        registry.add(
                "model-patchbay.gateway.base-url",
                () -> "http://127.0.0.1:" + gateway.getAddress().getPort());
    }

    // All scenarios use the same Spring context, including the dynamic gateway URL.
    static class GatewayLifecycle {
        @Bean
        AutoCloseable gatewayShutdown() {
            return () -> gateway.stop(0);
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
        jdbc.update(
                "DELETE FROM ticket_events WHERE ticket_id IN (SELECT id FROM tickets WHERE session_id=?)",
                session);
        jdbc.update("DELETE FROM tickets WHERE session_id=?", session);
        jdbc.update(
                "DELETE FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)",
                session);
        jdbc.update("DELETE FROM handoffs WHERE session_id=?", session);
        jdbc.update("DELETE FROM messages WHERE session_id = ?", session);
        jdbc.update("DELETE FROM turns WHERE session_id = ?", session);
        jdbc.update("DELETE FROM sessions WHERE id = ?", session);
    }

    HttpResponse<String> turnState(int turn) throws Exception {
        return client.send(
                HttpRequest.newBuilder(
                                URI.create(
                                        "http://127.0.0.1:"
                                                + port
                                                + "/api/sessions/"
                                                + session
                                                + "/turns/"
                                                + turn))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    String gatewayKey(String body) {
        return json.readTree(body).at("/metadata/idempotency_key").asString();
    }

    HttpResponse<String> send(String path, int turn, String content, String key) throws Exception {
        return post(
                "/" + session + path,
                Map.of("turnId", turn, "content", content, "idempotencyKey", key));
    }

    HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        var request =
                HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/api/sessions" + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
