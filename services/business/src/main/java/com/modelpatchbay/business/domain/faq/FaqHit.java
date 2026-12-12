package com.modelpatchbay.business.domain.faq;

import lombok.Getter;

@Getter
public class FaqHit {

    private final FaqEntry entry;
    private final double score;

    public FaqHit(FaqEntry entry, double score) {
        this.entry = entry;
        this.score = score;
    }
}
