package com.modelpatchbay.business.handoff.api;

import lombok.Data;

@Data
public class HandoffResponse {

    private String sessionId;
    private String handoffState;
    private int ticketCount;
}
