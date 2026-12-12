package com.modelpatchbay.business.api.handoff;

import lombok.Data;

@Data
public class HandoffResponse {

    private String sessionId;
    private String handoffState;
    private int ticketCount;
}
