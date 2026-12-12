package com.modelpatchbay.business.api.session;

import com.modelpatchbay.business.common.ApiResponse;
import com.modelpatchbay.business.api.handoff.HandoffRequest;
import com.modelpatchbay.business.api.handoff.HandoffResponse;
import com.modelpatchbay.business.application.ChatTurnService;
import com.modelpatchbay.business.application.SessionQueryService;
import com.modelpatchbay.business.application.StreamingSessionService;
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
    private final SessionQueryService sessionQueryService;
    private final StreamingSessionService streamingSessionService;

    public SessionController(
            ChatTurnService chatTurnService,
            SessionQueryService sessionQueryService,
            StreamingSessionService streamingSessionService
    ) {
        this.chatTurnService = chatTurnService;
        this.sessionQueryService = sessionQueryService;
        this.streamingSessionService = streamingSessionService;
    }

    @PostMapping
    public ApiResponse<CreateSessionResponse> create() {
        return ApiResponse.ok(sessionQueryService.createSession());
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
        return ApiResponse.ok(sessionQueryService.getSession(sessionId));
    }

    @GetMapping("/{sessionId}/turns/{turnId}")
    public ApiResponse<TurnView> turn(@PathVariable String sessionId, @PathVariable Integer turnId) {
        return ApiResponse.ok(sessionQueryService.getTurn(sessionId, turnId));
    }

    @PostMapping("/{sessionId}/handoff")
    public ApiResponse<HandoffResponse> handoff(
            @PathVariable String sessionId,
            @Valid @RequestBody HandoffRequest request
    ) {
        return ApiResponse.ok(chatTurnService.requestHandoff(sessionId, request));
    }
}
