package com.modelpatchbay.business.shared;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

public final class UtcClock {

    private UtcClock() {}

    public static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
