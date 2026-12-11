package com.modelpatchbay.business.session.api;

import com.modelpatchbay.business.common.ApiResponse;
import com.modelpatchbay.business.handoff.api.HandoffRequest;
import com.modelpatchbay.business.handoff.api.HandoffResponse;
import com.modelpatchbay.business.session.SessionService;
import com.modelpatchbay.business.session.StreamingSessionService;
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

    private final SessionService sessionService;
    private final StreamingSessionService streamingSessionService;

    public SessionController(
            SessionService sessionService,
            StreamingSessionService streamingSessionService
    ) {
        this.sessionService = sessionService;
        this.streamingSessionService = streamingSessionService;
    }

    @PostMapping
    public ApiResponse<CreateSessionResponse> create() {
        return ApiResponse.ok(sessionService.createSession());
    }

    @PostMapping("/{sessionId}/messages")
    public ApiResponse<SendMessageResponse> send(
            @PathVariable String sessionId,
            @Valid @RequestBody SendMessageRequest request
    ) {
        return ApiResponse.ok(sessionService.sendMessage(sessionId, request));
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

    @PostMapping("/{sessionId}/handoff")
    public ApiResponse<HandoffResponse> handoff(
            @PathVariable String sessionId,
            @Valid @RequestBody HandoffRequest request
    ) {
        return ApiResponse.ok(sessionService.requestHandoff(sessionId, request));
    }
}
