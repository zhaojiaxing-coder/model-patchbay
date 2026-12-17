package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

public interface StreamingMessageService {
    SseEmitter stream(String sessionId, SendMessageRequest request);
}
