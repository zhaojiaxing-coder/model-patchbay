package com.modelpatchbay.business.domain.faq;

import lombok.Getter;

@Getter
public class FaqHit {

    private final FaqEntry entry;
    private final int score;

    public FaqHit(FaqEntry entry, int score) {
        this.entry = entry;
        this.score = score;
    }
}
