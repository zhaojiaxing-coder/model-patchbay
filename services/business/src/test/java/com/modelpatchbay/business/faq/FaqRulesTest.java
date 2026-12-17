package com.modelpatchbay.business.faq;

import static org.assertj.core.api.Assertions.*;

import com.modelpatchbay.business.faq.model.FaqEvidence;
import com.modelpatchbay.business.faq.model.FaqEvidence.FaqSource;
import com.modelpatchbay.business.faq.model.FaqEvidencePolicy;
import com.modelpatchbay.business.intent.IntentAction;
import com.modelpatchbay.business.intent.IntentDecision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

class FaqRulesTest {
    @Test
    void reciprocalRanksOnlyCountEachDocumentOncePerChannel() {
        assertThat(HybridFaqRanking.fuse(List.of("a", "b", "b"), List.of("b", "c")))
                .containsExactly("b", "a", "c");
        assertThat(HybridFaqRanking.fuse(List.of(), List.of())).isEmpty();
    }

    @Test
    void tiesUseDocumentIdAndOnlyTopThreeSurvive() {
        assertThat(HybridFaqRanking.fuse(List.of("b", "y"), List.of("a", "z")))
                .containsExactly("a", "b", "y");
    }

    // M7 evidence rules apply only to FAQ answers, independently of the transport.
    @ParameterizedTest
    @CsvSource({
        "ANSWER, false, false, CLARIFY",
        "ANSWER, false, true, HANDOFF",
        "ANSWER, true, true, ANSWER",
        "DRAFT_TICKET, false, true, DRAFT_TICKET",
        "REFUSE, false, true, REFUSE"
    })
    void evidenceOnlyOverridesUnansweredFaq(
            IntentAction intent, boolean hit, boolean previousMiss, IntentAction expected) {
        var original =
                new IntentDecision(
                        intent,
                        IntentDecision.TaskType.FAQ_ANSWER,
                        IntentDecision.IssueType.FAQ,
                        List.of(),
                        IntentDecision.DecisionReason.FAQ_DEFAULT);
        var sources =
                hit ? List.of(new FaqSource("id", "title", "v1", "text")) : List.<FaqSource>of();
        var decision =
                FaqEvidencePolicy.decide(original, new FaqEvidence(sources, ""), previousMiss);
        assertThat(decision.getAction()).isEqualTo(expected);
        assertThat(decision.getReason().value())
                .isEqualTo(expected == intent ? "faq_default" : "faq_no_evidence");
    }
}
