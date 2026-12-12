package com.modelpatchbay.business.faq.model;

import java.util.List;

public record FaqEvidence(List<FaqSource> sources, String prompt) {
    public FaqEvidence { sources = List.copyOf(sources); }
}
