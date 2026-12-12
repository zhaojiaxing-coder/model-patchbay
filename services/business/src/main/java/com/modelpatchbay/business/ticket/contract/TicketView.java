package com.modelpatchbay.business.ticket.contract;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.Data;

@Data
public class TicketView {

    private String id;
    private String sessionId;
    private Integer sourceTurnId;
    private String status;
    private Map<String, Object> fields;
    private List<String> missingFields;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
