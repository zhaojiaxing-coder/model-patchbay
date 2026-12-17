package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.SessionContract.CreateSessionRequest;
import com.modelpatchbay.business.conversation.contract.SessionContract.CreateSessionResponse;
import com.modelpatchbay.business.conversation.contract.SessionContract.SessionView;
import com.modelpatchbay.business.conversation.contract.SessionContract.TurnView;

public interface SessionService {
    CreateSessionResponse createSession(CreateSessionRequest request);

    SessionView getSession(String sessionId);

    TurnView getTurn(String sessionId, Integer turnId);
}
