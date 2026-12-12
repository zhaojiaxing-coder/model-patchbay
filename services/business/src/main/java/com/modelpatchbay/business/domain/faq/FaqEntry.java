package com.modelpatchbay.business.domain.faq;

import lombok.Getter;

@Getter
public class FaqEntry {

    private final String id;
    private final String question;
    private final String answer;

    public FaqEntry(String id, String question, String answer) {
        this.id = id;
        this.question = question;
        this.answer = answer;
    }
}
