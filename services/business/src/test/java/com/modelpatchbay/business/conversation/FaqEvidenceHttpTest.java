package com.modelpatchbay.business.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class FaqEvidenceHttpTest extends ConversationHttpFixture {

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void faqEvidenceMatchesOutboundAndIsPreservedOnReplay(String path) throws Exception {
        var first = send(path, 1, "如何申请电子发票？", "faq-first");
        assertThat(first.statusCode()).isEqualTo(200);
        String payload = first.body();
        if (path.endsWith("stream")) {
            payload =
                    payload.lines()
                            .filter(line -> line.startsWith("data:") && line.contains("response"))
                            .findFirst()
                            .orElseThrow()
                            .substring(5)
                            .trim();
        }
        var data = json.readTree(payload).at(path.endsWith("stream") ? "/response" : "/data");
        assertThat(data.get("decisionReason").asString()).isEqualTo("invoice_faq");
        assertThat(data.at("/sources/0/id").asString()).isEqualTo("faq-invoice");
        assertThat(data.at("/sources/0/version").asString()).isEqualTo("2026-12-demo-v1");
        String outbound = requests.remove();
        assertThat(outbound).contains("faq-invoice", data.at("/sources/0/content").asString());
        assertThat(service.replay(turns.find(session, 1)).getSources().getFirst().getId())
                .isEqualTo("faq-invoice");
        var replay = send(path, 1, "如何申请电子发票？", "faq-first");
        assertThat(replay.body()).contains("faq-invoice", "2026-12-demo-v1");
        assertThat(requests).isEmpty();
        var history =
                client.send(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + port
                                                        + "/api/sessions/"
                                                        + session))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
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
        assertThat(snapshot.getFirst().getId()).isEqualTo("faq-invoice-download");
        assertThat(send(path, 1, "PDF下载", "fulltext").body()).contains("faq-invoice-download");
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void noEvidenceClarifiesThenHandsOffWithoutCallingGateway(String path) throws Exception {
        var first = send(path, 1, "星际旅行办理咨询", "miss-1");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body())
                .contains("CLARIFY", "WAITING_USER", "faq_no_evidence", "补充")
                .contains("\"sources\":[]", "\"gatewayRequestId\":null");
        if (path.endsWith("stream"))
            assertThat(first.body())
                    .containsOnlyOnce("event:done")
                    .doesNotContain("event:delta", "event:error");
        assertThat(send(path, 1, "星际旅行办理咨询", "miss-1").body()).isEqualTo(first.body());
        var second = send(path, 2, "星际旅行办理咨询", "miss-2");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body())
                .contains("HANDOFF", "WAITING_HUMAN", "REQUESTED", "faq_no_evidence");
        assertThat(send(path, 2, "星际旅行办理咨询", "miss-2").body()).isEqualTo(second.body());
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoffs WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)",
                                Integer.class,
                                session))
                .isEqualTo(1);
        assertThat(send(path, 3, "PDF下载", "after-handoff").statusCode()).isEqualTo(409);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT actor FROM handoff_events WHERE handoff_id IN (SELECT id FROM handoffs WHERE session_id=?)",
                                String.class,
                                session))
                .isEqualTo("system");
        assertThat(requests).isEmpty();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM turns WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void matchingEvidenceAndOtherBusinessClarificationsResetMissSequence(String path)
            throws Exception {
        assertThat(send(path, 1, "星际旅行办理咨询", "one").body()).contains("CLARIFY");
        assertThat(send(path, 2, "PDF下载", "hit").body()).contains("ANSWER", "faq-invoice-download");
        assertThat(requests.remove()).contains("faq-invoice-download");
        assertThat(send(path, 3, "星际旅行办理咨询", "two").body()).contains("CLARIFY", "WAITING_USER");
        assertThat(send(path, 4, "我要退款", "business").body())
                .contains("CLARIFY")
                .doesNotContain("faq_no_evidence");
        assertThat(send(path, 5, "星际旅行办理咨询", "three").body()).contains("CLARIFY", "WAITING_USER");
        assertThat(requests).isEmpty();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoffs WHERE session_id=?",
                                Integer.class,
                                session))
                .isZero();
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
            var first =
                    executor.submit(
                            () -> {
                                barrier.await(5, TimeUnit.SECONDS);
                                return send("/messages/stream", 2, "星际旅行办理咨询", "same");
                            });
            var second =
                    executor.submit(
                            () -> {
                                barrier.await(5, TimeUnit.SECONDS);
                                return send("/messages", 2, "星际旅行办理咨询", "same");
                            });
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertThat(java.util.List.of(a.statusCode(), b.statusCode()))
                    .allMatch(code -> code == 200 || code == 409)
                    .contains(200);
        }
        assertThat(send("/messages", 2, "星际旅行办理咨询", "same").body()).contains("HANDOFF");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM handoffs WHERE session_id=?",
                                Integer.class,
                                session))
                .isEqualTo(1);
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
}
