package com.modelpatchbay.business.conversation.contract;

import com.modelpatchbay.business.faq.model.FaqSource;
import java.util.List;
import java.util.Map;
import lombok.Data;

@Data
public class SendMessageResponse {

    private List<FaqSource> sources = List.of();
    private String sessionId;
    private Integer turnId;
    private String action;
    private String decisionReason;
    private String reply;
    private String sessionStatus;
    private int ticketCount;
    private String ticketId;
    private Map<String, Object> ticketFields;
    private String handoffState;
    private String businessTraceId;
    private String gatewayRequestId;
}
