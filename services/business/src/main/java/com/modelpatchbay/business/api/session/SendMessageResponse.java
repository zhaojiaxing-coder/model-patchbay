package com.modelpatchbay.business.api.session;

import java.util.Map;
import lombok.Data;

@Data
public class SendMessageResponse {

    private String sessionId;
    private Integer turnId;
    private String action;
    private String reply;
    private String sessionStatus;
    private int ticketCount;
    private String ticketId;
    private Map<String, Object> ticketFields;
    private String handoffState;
    private String businessTraceId;
    private String gatewayRequestId;
}
