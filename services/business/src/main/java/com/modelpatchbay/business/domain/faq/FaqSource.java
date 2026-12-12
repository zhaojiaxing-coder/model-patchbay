package com.modelpatchbay.business.domain.faq;

/** Snapshot of a document supplied as evidence, not a model-generated citation. */
public record FaqSource(String id, String title, String version, String content) { }
