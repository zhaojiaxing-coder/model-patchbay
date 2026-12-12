package com.modelpatchbay.business.domain.session;

import java.util.Map;
import lombok.Data;

@Data
public class TurnPersistResult {

    private String sessionStatus;
    private int ticketCount;
    private Map<String, Object> ticketFields;
    private String handoffState;
    private String ticketId;
}
