package com.modelpatchbay.business.shared;

import java.util.UUID;

public final class BusinessIds {

    private BusinessIds() {}

    public static String newId() {
        return UUID.randomUUID().toString();
    }
}
