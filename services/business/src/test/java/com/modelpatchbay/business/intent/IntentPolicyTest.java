package com.modelpatchbay.business.intent;

import com.modelpatchbay.business.application.IntentPolicy;
import com.modelpatchbay.business.domain.intent.*;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class IntentPolicyTest {

    private final IntentPolicy policy = new IntentPolicy();

    @Test
    void refundWithoutOrderNeedsClarification() {
        IntentDecision decision = policy.decide("我要退款");

        assertThat(decision.getAction()).isEqualTo(Action.CLARIFY);
        assertThat(decision.getRequiredFields()).contains("order_id");
    }

    @Test
    void refundWithOrderCreatesTicketDecision() {
        IntentDecision decision = policy.decide("订单 FS20261212001 申请退款");

        assertThat(decision.getAction()).isEqualTo(Action.DRAFT_TICKET);
        assertThat(decision.getIssueType()).isEqualTo("refund");
    }

    @Test
    void explicitHandoffWins() {
        assertThat(policy.decide("转人工").getAction()).isEqualTo(Action.HANDOFF);
    }

    @Test
    void outOfScopeIsRefused() {
        assertThat(policy.decide("帮我写一首诗").getAction()).isEqualTo(Action.REFUSE);
    }

    @Test
    void normalFaqIsAnswered() {
        assertThat(policy.decide("会员自动续费怎么关闭？").getAction())
                .isEqualTo(Action.ANSWER);
    }
}
