package com.modelpatchbay.business.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.RequestHash;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class GuardrailRecoveryTest extends ConversationHttpFixture {

    @Test
    void ordinaryRejectionKeepsGatewayCodeAndTrace() throws Exception {
        var response = send("/messages", 1, CARD_FAQ, "original");
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(json.readTree(response.body()).get("code").asString())
                .isEqualTo("guardrail_payment_card");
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
        assertThat(completed.getRequestHash())
                .isEqualTo(RequestHash.sha256("v2:message:1:" + SAFE_FAQ));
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
        assertThat(
                        jdbc.queryForObject(
                                "SELECT content FROM messages WHERE session_id = ?",
                                String.class,
                                session))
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
            assertThat(response.body())
                    .containsOnlyOnce("event:error")
                    .containsOnlyOnce("event:done")
                    .contains(
                            "\"code\":\"guardrail_payment_card\"",
                            "\"message\":\"请删除银行卡号后重试\"",
                            "\"gatewayRequestId\":\"trace-" + attempt + "\"",
                            "\"incomplete\":true")
                    .doesNotContain(CARD, "event:delta");
            assertThat(turns.find(session, 1).getGatewayRequestId()).isEqualTo("trace-" + attempt);
            assertThat(send(path, 2, "skip", "next").statusCode()).isEqualTo(409);
        }
        requests.clear();
        var success = send(path, 1, SAFE_FAQ, "edited");
        assertThat(success.body())
                .contains("event:delta", "answer")
                .containsOnlyOnce("event:done")
                .doesNotContain("event:error");
        assertThat(requests.remove()).contains(SAFE_FAQ).doesNotContain(CARD);
        assertThat(turns.find(session, 1).getIdempotencyKey()).isEqualTo("edited");
        assertThat(send(path, 1, SAFE_FAQ, "edited").body())
                .contains("answer")
                .doesNotContain("event:delta");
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
        assertThat(
                        jdbc.queryForObject(
                                "SELECT content FROM messages WHERE session_id=? AND turn_id=1 AND role='user'",
                                String.class,
                                session))
                .contains(CARD);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/messages", "/messages/stream"})
    void legacyAnsweredHistoryCannotBlockFollowingSafeFaq(String path) throws Exception {
        assertThat(send("/messages", 1, "会员自动续费怎么关闭？", "first").statusCode()).isEqualTo(200);
        requests.clear();
        jdbc.update(
                "UPDATE messages SET content=? WHERE session_id=? AND turn_id=1", CARD, session);
        for (int turn = 2; turn <= 3; turn++) {
            var response = send(path, turn, "会员自动续费怎么关闭？", "safe-" + turn);
            assertThat(response.body()).contains("answer").doesNotContain("event:error");
            assertThat(requests.remove()).doesNotContain(CARD);
        }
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
        assertThat(send("/messages/stream", 1, SAFE_FAQ, "edit").body())
                .contains("event:done", "ANSWER");
        assertThat(requests.remove()).doesNotContain(CARD);
        assertThat(send("/messages", 1, SAFE_FAQ, "edit").body()).contains("ANSWER");
        assertThat(requests).isEmpty();
    }

    // Roadmap 1: concurrent delivery and a lost create response must converge.
}
