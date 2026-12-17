package com.modelpatchbay.business.faq.model;

import com.fasterxml.jackson.annotation.JsonCreator;

import lombok.AllArgsConstructor;
import lombok.Value;

import java.util.List;

@Value
public class FaqEvidence {
    List<FaqSource> sources;
    String prompt;

    public FaqEvidence(List<FaqSource> sources, String prompt) {
        this.sources = List.copyOf(sources);
        this.prompt = prompt;
    }

    /** Snapshot of a document supplied as evidence, not a model-generated citation. */
    @Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    public static class FaqSource {
        String id;
        String title;
        String version;
        String content;
    }
}
