package com.modelpatchbay.business.application;

import com.modelpatchbay.business.api.session.CreateSessionResponse;
import com.modelpatchbay.business.api.session.SessionView;
import org.springframework.stereotype.Service;

/** Session lifecycle and read use cases. */
@Service
public class SessionQueryService {

    private final ChatTurnService chatTurnService;

    public SessionQueryService(ChatTurnService chatTurnService) {
        this.chatTurnService = chatTurnService;
    }

    public CreateSessionResponse createSession() {
        return chatTurnService.createSession();
    }

    public SessionView getSession(String sessionId) {
        return chatTurnService.getSession(sessionId);
    }
}
