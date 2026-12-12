package com.modelpatchbay.business.domain.faq;

import java.util.List;

public record FaqEvidence(List<FaqSource> sources, String prompt) {
    public FaqEvidence { sources = List.copyOf(sources); }
}
