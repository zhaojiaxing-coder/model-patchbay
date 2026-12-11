package com.modelpatchbay.business.session.api;

import lombok.Data;

@Data
public class MessageView {

    private Integer turnId;
    private String role;
    private String content;
    private String action;
    private String gatewayRequestId;
    private String businessTraceId;
}
