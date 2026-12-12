package com.modelpatchbay.business.ticket;

import static org.assertj.core.api.Assertions.assertThat;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.ticket.application.TicketService;
import com.modelpatchbay.business.ticket.model.TicketFields;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=${BUSINESS_TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "BUSINESS_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class TicketDecisionTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired TicketService tickets;
    private final HttpClient client = HttpClient.newHttpClient();
    private String session;
    private String ticket;

    @BeforeEach
    void seed() {
        session = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO sessions(id,status,created_at,updated_at) VALUES (?, 'ACTIVE',now(),now())", session);
        jdbc.update("INSERT INTO turns(session_id,turn_id,idempotency_key,request_hash,status,claim_token,created_at,updated_at) VALUES (?,1,'seed','seed','COMPLETED','seed',now(),now())", session);
        ticket = draft("FS123456", "refund");
    }

    private String draft(String order, String issue) {
        TicketFields fields = new TicketFields();
        fields.setOrderId(order);
        fields.setIssueType(issue);
        fields.setPriority("normal");
        fields.setSummary("original summary");
        return tickets.createDraft(session, 1, issue, order, fields, "create", UUID.randomUUID().toString(), "hash").getId();
    }

    @AfterEach
    void cleanup() {
        client.close();
        jdbc.update("DELETE FROM ticket_events WHERE ticket_id IN (SELECT id FROM tickets WHERE session_id=?)", session);
        jdbc.update("DELETE FROM tickets WHERE session_id=?", session);
        jdbc.update("DELETE FROM turns WHERE session_id=?", session);
        jdbc.update("DELETE FROM sessions WHERE id=?", session);
    }

    @Test
    void confirmationMergesPersistsSynchronizesAndAudits() throws Exception {
        var response = decide("confirm", "confirm", Map.of("order_id", "FS654321", "issue_type", "invoice", "priority", "high"));
        assertThat(response.statusCode()).isEqualTo(200);
        var returned = json.readTree(response.body()).at("/data/fields");
        assertThat(returned.get("summary").asString()).isEqualTo("original summary");
        assertThat(returned.get("order_id").asString()).isEqualTo("FS654321");
        var get = client.send(HttpRequest.newBuilder(URI.create(url())).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(json.readTree(get.body()).at("/data/fields")).isEqualTo(returned);
        assertThat(tickets.get(ticket).getOrderId()).isEqualTo("FS654321");
        assertThat(tickets.get(ticket).getIssueType()).isEqualTo("invoice");
        String audit = jdbc.queryForObject("SELECT payload_json FROM ticket_events WHERE ticket_id=? AND event_type='CONFIRMED'", String.class, ticket);
        assertThat(json.readTree(audit).get("fields")).isEqualTo(returned);
    }

    @Test
    void samePayloadReplaysAndChangedPayloadConflicts() throws Exception {
        var fields = Map.<String, Object>of("summary", "edited");
        var first = decide("confirm", "same", fields);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(decide("confirm", "same", fields).body()).isEqualTo(first.body());
        assertThat(decide("confirm", "same", Map.of("summary", "different")).statusCode()).isEqualTo(409);
        assertThat(decide("confirm", "same", Map.of("priority", "invalid")).statusCode()).isEqualTo(409);
        assertThat(decide("cancel", "same", fields).statusCode()).isEqualTo(409);
        assertThat(eventCount()).isEqualTo(2);
    }

    @Test
    void finalMergedFieldsMustMeetChangedIssueRequirements() throws Exception {
        String original = ticket;
        ticket = draft(null, "bug");
        assertThat(decide("confirm", "missing-order", Map.of("issue_type", "refund")).statusCode()).isEqualTo(400);
        assertThat(tickets.get(ticket).getStatus()).isEqualTo("DRAFT");
        assertThat(eventCount()).isEqualTo(1);
        assertThat(decide("confirm", "missing-order", Map.of("issue_type", "invoice")).statusCode()).isEqualTo(400);
        assertThat(decide("confirm", "valid", Map.of("issue_type", "refund", "order_id", "FS456789")).statusCode()).isEqualTo(200);
        assertThat(tickets.get(ticket).getOrderId()).isEqualTo("FS456789");
        ticket = original;
    }

    @Test
    void invalidFieldsDoNotChangeDraft() throws Exception {
        for (var fields : List.of(Map.of("unknown", "value"), Map.of("summary", 42),
                Map.of("priority", "urgent"), Map.of("issue_type", "invalid"),
                Map.of("summary", " "), Map.of("order_id", "x".repeat(65)),
                Map.of("summary", "x".repeat(201)), Map.of("contact", "x".repeat(256)))) {
            assertThat(decide("confirm", "invalid", fields).statusCode()).as(fields.toString()).isEqualTo(400);
        }
        var nullField = new HashMap<String, Object>();
        nullField.put("summary", null);
        assertThat(decide("confirm", "null", nullField).statusCode()).isEqualTo(400);
        assertThat(tickets.get(ticket).getStatus()).isEqualTo("DRAFT");
        assertThat(eventCount()).isEqualTo(1);
    }

    @Test
    void cancelPreservesFields() throws Exception {
        String before = tickets.get(ticket).getFieldsJson();
        assertThat(decide("cancel", "cancel", Map.of("summary", "must not persist")).statusCode()).isEqualTo(200);
        assertThat(tickets.get(ticket).getFieldsJson()).isEqualTo(before);
        assertThat(decide("cancel", "cancel", Map.of("summary", "changed")).statusCode()).isEqualTo(409);
    }

    @Test
    void duplicateOrderIssueRollsBackStatusFieldsAndAudit() throws Exception {
        draft("FS654321", "invoice");
        String before = tickets.get(ticket).getFieldsJson();
        assertThat(decide("confirm", "collision", Map.of("order_id", "FS654321", "issue_type", "invoice")).statusCode()).isEqualTo(409);
        assertThat(tickets.get(ticket).getStatus()).isEqualTo("DRAFT");
        assertThat(tickets.get(ticket).getFieldsJson()).isEqualTo(before);
        assertThat(tickets.get(ticket).getOrderId()).isEqualTo("FS123456");
        assertThat(eventCount()).isEqualTo(1);
        assertThat(decide("confirm", "collision", Map.of("summary", "valid retry")).statusCode()).isEqualTo(200);
    }

    @Test
    void insertConflictLeavesOneDraftAndReturnsBusinessConflict() {
        String index = "ticket_conflict_" + session.replace("-", "");
        jdbc.execute("CREATE UNIQUE INDEX " + index + " ON tickets (session_id) WHERE session_id = '" + session + "'");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> draft("FS654321", "invoice"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getStatus().value()).isEqualTo(409));
            assertThat(tickets.listBySession(session)).hasSize(1);
            assertThat(eventCount()).isEqualTo(1);
        } finally {
            jdbc.execute("DROP INDEX " + index);
        }
    }

    @Test
    void confirmAndCancelHaveOneWinner() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var confirm = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return decide("confirm", "race", Map.of()).statusCode();
            });
            var cancel = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return decide("cancel", "race", Map.of()).statusCode();
            });
            assertThat(List.of(confirm.get(10, TimeUnit.SECONDS), cancel.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(eventCount()).isEqualTo(2);
    }

    @Test
    void concurrentIdenticalConfirmationReplays() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return decide("confirm", "race", Map.of("summary", "same"));
            });
            var second = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return decide("confirm", "race", Map.of("summary", "same"));
            });
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertThat(a.statusCode()).isEqualTo(200);
            assertThat(b.statusCode()).isEqualTo(200);
            assertThat(b.body()).isEqualTo(a.body());
        }
        assertThat(eventCount()).isEqualTo(2);
    }

    private int eventCount() {
        return jdbc.queryForObject("SELECT count(*) FROM ticket_events WHERE ticket_id=?", Integer.class, ticket);
    }

    private String url() {
        return "http://127.0.0.1:" + port + "/api/tickets/" + ticket;
    }

    private HttpResponse<String> decide(String action, String key, Map<String, ?> fields) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url() + "/" + action))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("idempotencyKey", key, "fields", fields))))
                .build(), HttpResponse.BodyHandlers.ofString());
    }
}
