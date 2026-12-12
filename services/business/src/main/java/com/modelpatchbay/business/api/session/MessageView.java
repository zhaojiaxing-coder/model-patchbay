package com.modelpatchbay.business.api.session;

import lombok.Data;
import java.util.List;
import com.modelpatchbay.business.domain.faq.FaqSource;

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
