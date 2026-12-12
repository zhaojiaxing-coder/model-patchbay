package com.modelpatchbay.business.api.session;

import lombok.Data;

@Data
public class CreateSessionResponse {

    private String sessionId;
    private String status;

    public CreateSessionResponse() {
    }

    public CreateSessionResponse(String sessionId, String status) {
        this.sessionId = sessionId;
        this.status = status;
    }
}
