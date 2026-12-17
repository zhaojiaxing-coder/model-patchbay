package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.MessageContract.HandoffRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.HandoffResponse;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;

public interface MessageService {
    SendMessageResponse sendMessage(String sessionId, SendMessageRequest request);

    HandoffResponse requestHandoff(String sessionId, HandoffRequest request);
}
