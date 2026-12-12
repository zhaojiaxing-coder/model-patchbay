package com.modelpatchbay.business.api.session;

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
