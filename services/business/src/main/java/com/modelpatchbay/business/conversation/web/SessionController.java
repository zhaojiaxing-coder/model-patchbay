package com.modelpatchbay.business.conversation.web;

import com.modelpatchbay.business.conversation.application.ChatTurnService;
import com.modelpatchbay.business.conversation.application.SessionService;
import com.modelpatchbay.business.conversation.application.StreamingSessionService;
import com.modelpatchbay.business.conversation.contract.CreateSessionRequest;
import com.modelpatchbay.business.conversation.contract.CreateSessionResponse;
import com.modelpatchbay.business.conversation.contract.HandoffRequest;
import com.modelpatchbay.business.conversation.contract.HandoffResponse;
import com.modelpatchbay.business.conversation.contract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.SendMessageResponse;
import com.modelpatchbay.business.conversation.contract.SessionView;
import com.modelpatchbay.business.conversation.contract.TurnView;
import com.modelpatchbay.business.shared.web.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final ChatTurnService chatTurnService;
    private final SessionService sessionService;
    private final StreamingSessionService streamingSessionService;

    public SessionController(
            ChatTurnService chatTurnService,
            SessionService sessionService,
            StreamingSessionService streamingSessionService
    ) {
        this.chatTurnService = chatTurnService;
        this.sessionService = sessionService;
        this.streamingSessionService = streamingSessionService;
    }

    @PostMapping
    public ApiResponse<CreateSessionResponse> create(
            @RequestBody(required = false) CreateSessionRequest request
    ) {
        return ApiResponse.ok(sessionService.createSession(request));
    }

    @PostMapping("/{sessionId}/messages")
    public ApiResponse<SendMessageResponse> send(
            @PathVariable String sessionId,
            @Valid @RequestBody SendMessageRequest request
    ) {
        return ApiResponse.ok(chatTurnService.sendMessage(sessionId, request));
    }

    @PostMapping("/{sessionId}/messages/stream")
    public SseEmitter stream(
            @PathVariable String sessionId,
            @Valid @RequestBody SendMessageRequest request
    ) {
        return streamingSessionService.stream(sessionId, request);
    }

    @GetMapping("/{sessionId}")
    public ApiResponse<SessionView> get(@PathVariable String sessionId) {
        return ApiResponse.ok(sessionService.getSession(sessionId));
    }

    @GetMapping("/{sessionId}/turns/{turnId}")
    public ApiResponse<TurnView> turn(@PathVariable String sessionId, @PathVariable Integer turnId) {
        return ApiResponse.ok(sessionService.getTurn(sessionId, turnId));
    }

    @PostMapping("/{sessionId}/handoff")
    public ApiResponse<HandoffResponse> handoff(
            @PathVariable String sessionId,
            @Valid @RequestBody HandoffRequest request
    ) {
        return ApiResponse.ok(chatTurnService.requestHandoff(sessionId, request));
    }
}
