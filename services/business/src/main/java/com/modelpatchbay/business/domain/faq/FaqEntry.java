package com.modelpatchbay.business.domain.faq;

import lombok.Getter;

@Getter
public class FaqEntry {

    private final String id;
    private final String question;
    private final String answer;
    private final String keywords;
    private final String version;

    public FaqEntry(String id, String question, String answer) {
        this(id, question, answer, question, "legacy");
    }

    public FaqEntry(String id, String question, String answer, String keywords, String version) {
        this.keywords = keywords;
        this.version = version;
        this.id = id;
        this.question = question;
        this.answer = answer;
    }
}
