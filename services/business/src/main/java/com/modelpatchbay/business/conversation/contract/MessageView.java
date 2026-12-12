package com.modelpatchbay.business.conversation.contract;

import com.modelpatchbay.business.faq.model.FaqSource;
import java.util.List;
import lombok.Data;

@Data
public class MessageView {

    private List<FaqSource> sources = List.of();
    private Integer turnId;
    private String role;
    private String content;
    private String action;
    private String gatewayRequestId;
    private String businessTraceId;
}
