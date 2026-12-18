package com.modelpatchbay.business.evaluation.model;

import lombok.Data;

@Data
public class OutboxTakenEvent {
    private String eventId;
    private String jobId;
    private int generation;
    private String routingKey;
    private String payloadText;
    private String publishToken;
    private int publishAttempts;
}
