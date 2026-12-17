package com.modelpatchbay.business.conversation.web;

import com.modelpatchbay.business.conversation.application.MessageService;
import com.modelpatchbay.business.conversation.application.SessionService;
import com.modelpatchbay.business.conversation.application.StreamingMessageService;
import com.modelpatchbay.business.conversation.contract.MessageContract.HandoffRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.HandoffResponse;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.contract.SessionContract.CreateSessionRequest;
import com.modelpatchbay.business.conversation.contract.SessionContract.CreateSessionResponse;
import com.modelpatchbay.business.conversation.contract.SessionContract.SessionView;
import com.modelpatchbay.business.conversation.contract.SessionContract.TurnView;
import com.modelpatchbay.business.shared.web.ApiResponse;

import jakarta.validation.Valid;

import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/sessions")
public class SessionController {

    private final MessageService messages;
    private final SessionService sessions;
    private final StreamingMessageService streamingMessages;

    @PostMapping
    public ApiResponse<CreateSessionResponse> create(
            @RequestBody(required = false) CreateSessionRequest request) {
        return ApiResponse.ok(sessions.createSession(request));
    }

    @PostMapping("/{sessionId}/messages")
    public ApiResponse<SendMessageResponse> send(
            @PathVariable String sessionId, @Valid @RequestBody SendMessageRequest request) {
        return ApiResponse.ok(messages.sendMessage(sessionId, request));
    }

    @PostMapping("/{sessionId}/messages/stream")
    public SseEmitter stream(
            @PathVariable String sessionId, @Valid @RequestBody SendMessageRequest request) {
        return streamingMessages.stream(sessionId, request);
    }

    @GetMapping("/{sessionId}")
    public ApiResponse<SessionView> get(@PathVariable String sessionId) {
        return ApiResponse.ok(sessions.getSession(sessionId));
    }

    @GetMapping("/{sessionId}/turns/{turnId}")
    public ApiResponse<TurnView> turn(
            @PathVariable String sessionId, @PathVariable Integer turnId) {
        return ApiResponse.ok(sessions.getTurn(sessionId, turnId));
    }

    @PostMapping("/{sessionId}/handoff")
    public ApiResponse<HandoffResponse> handoff(
            @PathVariable String sessionId, @Valid @RequestBody HandoffRequest request) {
        return ApiResponse.ok(messages.requestHandoff(sessionId, request));
    }
}
