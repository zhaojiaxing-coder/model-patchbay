package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.gateway.stream.GatewayStream;
import com.modelpatchbay.business.gateway.stream.GatewayStreamClient;
import com.modelpatchbay.business.gateway.stream.GatewayStreamEvent;
import com.modelpatchbay.business.gateway.stream.GatewayStreamHandle;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class StreamingSessionService {

    private static final Logger log = LoggerFactory.getLogger(StreamingSessionService.class);

    private final TurnService turnService;
    private final TurnWorkflow workflow;
    private final GatewayChatService gateway;
    private final GatewayStreamClient streamClient;
    private final ExecutorService executor;

    public StreamingSessionService(
            TurnService turnService,
            TurnWorkflow workflow,
            GatewayChatService gateway,
            GatewayStreamClient streamClient,
            ExecutorService executor
    ) {
        this.turnService = turnService;
        this.workflow = workflow;
        this.gateway = gateway;
        this.streamClient = streamClient;
        this.executor = executor;
    }

    protected SseEmitter newEmitter() {
        return new SseEmitter(0L);
    }

    public SseEmitter stream(String sessionId, SendMessageRequest request) {
        TurnClaim claim = workflow.claim(sessionId, request);
        var turn = claim.getTurn();
        SseEmitter emitter = newEmitter();
        if (claim.isReplay()) {
            sendDone(emitter, turnService.replay(turn));
            return emitter;
        }

        try {
            switch (workflow.plan(claim, request.getContent())) {
                case TurnWorkflow.Local local -> sendDone(emitter, workflow.completeLocal(local));
                case TurnWorkflow.Answer answer -> streamAnswer(emitter, answer);
            }
        } catch (TurnWorkflow.RetrievalFailed exception) {
            fail(turn);
            sendError(emitter, "FAQ_RETRIEVAL_FAILED", "资料检索失败，请稍后重试。", null);
        } catch (RuntimeException exception) {
            fail(turn);
            sendError(emitter, "TURN_PERSIST_FAILED", "cannot persist turn", null);
        }
        return emitter;
    }

    private void streamAnswer(SseEmitter emitter, TurnWorkflow.Answer answer) {
        var turn = answer.turn();
        AtomicBoolean terminal = new AtomicBoolean(false);
        AtomicReference<GatewayStreamHandle> handleRef = new AtomicReference<>();
        AtomicReference<GatewayStream> streamRef = new AtomicReference<>();
        Runnable cancel = () -> closeAndFail(handleRef, streamRef, terminal, turn);
        emitter.onCompletion(cancel);
        emitter.onTimeout(cancel);
        emitter.onError(error -> cancel.run());

        executor.submit(() -> {
            GatewayStreamHandle handle = null;
            GatewayStream stream = null;
            try {
                handle = streamClient.open(gateway.streamRequest(answer));
                handleRef.set(handle);
                if (terminal.get()) {
                    return;
                }
                stream = handle.stream();
                streamRef.set(stream);
                if (terminal.get()) {
                    return;
                }

                StringBuilder content = new StringBuilder();
                while (stream.hasNext()) {
                    GatewayStreamEvent event = stream.next();
                    if ("delta".equals(event.getKind()) && event.getContent() != null) {
                        content.append(event.getContent());
                        emitter.send(SseEmitter.event().name("delta")
                                .data(Map.of(JsonFields.CONTENT, event.getContent())));
                    } else if ("done".equals(event.getKind())) {
                        if (event.isIncomplete()) {
                            failIncomplete(emitter, terminal, turn, "STREAM_INCOMPLETE");
                        } else {
                            completeAnswer(emitter, terminal, answer, content.toString(), event.getRequestId());
                        }
                        return;
                    } else if ("error".equals(event.getKind())) {
                        failIncomplete(emitter, terminal, turn,
                                event.getCode() == null ? "GATEWAY_STREAM_ERROR" : event.getCode());
                        return;
                    }
                }
                failIncomplete(emitter, terminal, turn, "STREAM_INCOMPLETE");
            } catch (Exception exception) {
                if (exception instanceof GatewayException rejection && rejection.isPaymentCard()) {
                    if (terminal.compareAndSet(false, true)) {
                        turnService.failPaymentCard(turn, rejection.getRequestId());
                        sendError(emitter, rejection.getCode(), rejection.getMessage(), rejection.getRequestId());
                    }
                    return;
                }
                if (!terminal.get()) {
                    log.error("streaming answer failed", exception);
                }
                failIncomplete(emitter, terminal, turn, "GATEWAY_STREAM_ERROR");
            } finally {
                if (stream != null) {
                    stream.close();
                }
                if (handle != null) {
                    handle.close();
                }
                streamRef.set(null);
                handleRef.set(null);
            }
        });
    }

    private void completeAnswer(
            SseEmitter emitter,
            AtomicBoolean terminal,
            TurnWorkflow.Answer answer,
            String reply,
            String gatewayRequestId
    ) {
        if (!terminal.compareAndSet(false, true)) {
            return;
        }
        try {
            sendDone(emitter, workflow.completeAnswer(answer, reply, gatewayRequestId));
        } catch (RuntimeException exception) {
            fail(answer.turn());
            sendFailure(emitter, "TURN_PERSIST_FAILED");
        }
    }

    private void fail(TurnEntity turn) {
        turnService.fail(turn.getSessionId(), turn.getTurnId(), turn.getClaimToken());
    }

    private void failIncomplete(SseEmitter emitter, AtomicBoolean terminal, TurnEntity turn, String code) {
        if (terminal.compareAndSet(false, true)) {
            fail(turn);
            sendFailure(emitter, code);
        }
    }

    private void sendFailure(SseEmitter emitter, String code) {
        sendError(emitter, code, "stream did not complete", null);
    }

    private void closeAndFail(
            AtomicReference<GatewayStreamHandle> handleRef,
            AtomicReference<GatewayStream> streamRef,
            AtomicBoolean terminal,
            TurnEntity turn
    ) {
        GatewayStreamHandle handle = handleRef.getAndSet(null);
        if (handle != null) {
            handle.cancel();
        }
        GatewayStream stream = streamRef.getAndSet(null);
        if (stream != null) {
            stream.close();
        }
        if (terminal.compareAndSet(false, true)) {
            fail(turn);
        }
    }

    private void sendDone(SseEmitter emitter, SendMessageResponse response) {
        try {
            emitter.send(SseEmitter.event().name("done").data(Map.of(JsonFields.RESPONSE, response)));
        } catch (IOException ignored) {
            // client is gone
        } finally {
            emitter.complete();
        }
    }

    private void sendError(SseEmitter emitter, String code, String message, String requestId) {
        Map<String, String> error = new HashMap<>();
        error.put(JsonFields.CODE, code);
        error.put(JsonFields.MESSAGE, message);
        if (requestId != null) {
            error.put("gatewayRequestId", requestId);
        }
        try {
            emitter.send(SseEmitter.event().name("error").data(error));
            emitter.send(SseEmitter.event().name("done").data(Map.of(JsonFields.INCOMPLETE, true)));
        } catch (IOException ignored) {
            // client is gone
        } finally {
            emitter.complete();
        }
    }
}
