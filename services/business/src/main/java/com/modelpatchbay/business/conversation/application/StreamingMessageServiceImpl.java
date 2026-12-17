package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.gateway.stream.GatewayStream;
import com.modelpatchbay.business.gateway.stream.GatewayStreamClient;
import com.modelpatchbay.business.gateway.stream.GatewayStreamEvent;
import com.modelpatchbay.business.gateway.stream.GatewayStreamEvent.Kind;
import com.modelpatchbay.business.gateway.stream.GatewayStreamHandle;
import com.modelpatchbay.business.shared.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;

@Slf4j
@Service
@RequiredArgsConstructor
public class StreamingMessageServiceImpl implements StreamingMessageService {

    private static final class StreamField {
        static final String CODE = "code";
        static final String MESSAGE = "message";
        static final String CONTENT = "content";
        static final String INCOMPLETE = "incomplete";
        static final String RESPONSE = "response";
        static final String GATEWAY_REQUEST_ID = "gatewayRequestId";
    }

    private final TurnTransactionService turnService;
    private final MessageWorkflow workflow;
    private final GatewayRequestFactory requests;
    private final GatewayStreamClient streamClient;
    private final ExecutorService executor;

    protected SseEmitter newEmitter() {
        return new SseEmitter(0L);
    }

    @Override
    public SseEmitter stream(String sessionId, SendMessageRequest request) {
        var claim = workflow.start(sessionId, request);
        var turn = claim.getTurn();
        if (claim.isReplay()) {
            var replay = turnService.replay(turn);
            SseEmitter emitter = newEmitter();
            sendDone(emitter, replay);
            return emitter;
        }

        SseEmitter emitter = newEmitter();
        try {
            switch (workflow.plan(claim, request.getContent())) {
                case MessageWorkflow.LocalReply local ->
                        sendDone(emitter, workflow.completeLocal(local));
                case MessageWorkflow.GatewayAnswer answer -> streamAnswer(emitter, answer);
            }
        } catch (MessageWorkflow.FaqRetrievalException exception) {
            fail(turn);
            sendError(emitter, ErrorCode.FAQ_RETRIEVAL_FAILED.name(), "资料检索失败，请稍后重试。", null);
        } catch (RuntimeException exception) {
            fail(turn);
            sendError(emitter, ErrorCode.TURN_PERSIST_FAILED.name(), "cannot persist turn", null);
        }
        return emitter;
    }

    private void streamAnswer(SseEmitter emitter, MessageWorkflow.GatewayAnswer answer) {
        var turn = answer.getTurn();
        var lifecycle = new StreamLifecycle(emitter, () -> fail(turn));

        executor.submit(
                () -> {
                    GatewayStreamHandle handle = null;
                    GatewayStream stream = null;
                    try {
                        handle = streamClient.open(requests.streamRequest(answer));
                        lifecycle.attach(handle);
                        if (lifecycle.ended()) {
                            return;
                        }
                        stream = handle.stream();
                        lifecycle.attach(stream);
                        if (lifecycle.ended()) {
                            return;
                        }

                        StringBuilder content = new StringBuilder();
                        while (stream.hasNext()) {
                            GatewayStreamEvent event = stream.next();
                            if (event.getKind() == Kind.DELTA && event.getContent() != null) {
                                content.append(event.getContent());
                                emitter.send(
                                        SseEmitter.event()
                                                .name(Kind.DELTA.getWireName())
                                                .data(
                                                        Map.of(
                                                                StreamField.CONTENT,
                                                                event.getContent())));
                            } else if (event.getKind() == Kind.DONE) {
                                if (event.isIncomplete()) {
                                    failIncomplete(
                                            emitter,
                                            lifecycle,
                                            turn,
                                            ErrorCode.STREAM_INCOMPLETE.name());
                                } else {
                                    completeAnswer(
                                            emitter,
                                            lifecycle,
                                            answer,
                                            content.toString(),
                                            event.getRequestId());
                                }
                                return;
                            } else if (event.getKind() == Kind.ERROR) {
                                failIncomplete(
                                        emitter,
                                        lifecycle,
                                        turn,
                                        event.getCode() == null
                                                ? ErrorCode.GATEWAY_STREAM_ERROR.name()
                                                : event.getCode());
                                return;
                            }
                        }
                        failIncomplete(
                                emitter, lifecycle, turn, ErrorCode.STREAM_INCOMPLETE.name());
                    } catch (Exception exception) {
                        if (exception instanceof GatewayException rejection
                                && rejection.isPaymentCard()) {
                            if (lifecycle.takeTerminal()) {
                                turnService.failPaymentCard(turn, rejection.getRequestId());
                                sendError(
                                        emitter,
                                        rejection.getCode(),
                                        rejection.getMessage(),
                                        rejection.getRequestId());
                            }
                            return;
                        }
                        if (!lifecycle.ended()) {
                            log.error("streaming answer failed", exception);
                        }
                        failIncomplete(
                                emitter, lifecycle, turn, ErrorCode.GATEWAY_STREAM_ERROR.name());
                    } finally {
                        if (stream != null) {
                            stream.close();
                        }
                        if (handle != null) {
                            handle.close();
                        }
                        lifecycle.detach();
                    }
                });
    }

    private void completeAnswer(
            SseEmitter emitter,
            StreamLifecycle lifecycle,
            MessageWorkflow.GatewayAnswer answer,
            String reply,
            String gatewayRequestId) {
        if (!lifecycle.takeTerminal()) {
            return;
        }
        try {
            sendDone(emitter, workflow.completeAnswer(answer, reply, gatewayRequestId));
        } catch (RuntimeException exception) {
            fail(answer.getTurn());
            sendFailure(emitter, ErrorCode.TURN_PERSIST_FAILED.name());
        }
    }

    private void fail(TurnEntity turn) {
        turnService.fail(turn.getSessionId(), turn.getTurnId(), turn.getClaimToken());
    }

    private void failIncomplete(
            SseEmitter emitter, StreamLifecycle lifecycle, TurnEntity turn, String code) {
        if (lifecycle.takeTerminal()) {
            fail(turn);
            sendFailure(emitter, code);
        }
    }

    private void sendFailure(SseEmitter emitter, String code) {
        sendError(emitter, code, "stream did not complete", null);
    }

    private void sendDone(SseEmitter emitter, SendMessageResponse response) {
        try {
            emitter.send(
                    SseEmitter.event()
                            .name(Kind.DONE.getWireName())
                            .data(Map.of(StreamField.RESPONSE, response)));
        } catch (IOException ignored) {
            // client is gone
        } finally {
            emitter.complete();
        }
    }

    private void sendError(SseEmitter emitter, String code, String message, String requestId) {
        Map<String, String> error = new HashMap<>();
        error.put(StreamField.CODE, code);
        error.put(StreamField.MESSAGE, message);
        if (requestId != null) {
            error.put(StreamField.GATEWAY_REQUEST_ID, requestId);
        }
        try {
            emitter.send(SseEmitter.event().name(Kind.ERROR.getWireName()).data(error));
            emitter.send(
                    SseEmitter.event()
                            .name(Kind.DONE.getWireName())
                            .data(Map.of(StreamField.INCOMPLETE, true)));
        } catch (IOException ignored) {
            // client is gone
        } finally {
            emitter.complete();
        }
    }
}
