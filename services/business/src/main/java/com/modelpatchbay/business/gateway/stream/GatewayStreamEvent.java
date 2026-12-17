package com.modelpatchbay.business.gateway.stream;

import lombok.Data;
import lombok.Getter;

@Data
public class GatewayStreamEvent {

    @Getter
    @lombok.RequiredArgsConstructor
    public enum Kind {
        DELTA("delta"),
        DONE("done"),
        ERROR("error");

        private final String wireName;

        static Kind fromWire(String name) {
            if (ERROR.wireName.equals(name)) return ERROR;
            if (DONE.wireName.equals(name)) return DONE;
            return DELTA;
        }
    }

    private Kind kind;
    private String content;
    private String finishReason;
    private boolean incomplete;
    private String code;
    private String message;
    private String requestId;
}
