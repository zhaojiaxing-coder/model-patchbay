package com.modelpatchbay.business.conversation.contract;

import lombok.Data;

@Data
public class HandoffResponse {

    private String sessionId;
    private String handoffState;
    private int ticketCount;
}
