package com.modelpatchbay.business.conversation.contract;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Data;

@Data
public class SessionView {

    private String sessionId;
    private String status;
    private List<MessageView> messages = new ArrayList<>();
    private int ticketCount;
    private String ticketId;
    private Map<String, Object> ticketFields;
    private String handoffState;
}
