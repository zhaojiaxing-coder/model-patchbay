package com.modelpatchbay.business.ticket.contract;

import jakarta.validation.constraints.Size;
import java.util.Map;
import lombok.Data;

@Data
public class TicketDecisionRequest {

    @Size(max = 128)
    private String idempotencyKey;

    private Map<String, Object> fields;
}
