package com.modelpatchbay.business.shared;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

public final class Time {

    private Time() {
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
