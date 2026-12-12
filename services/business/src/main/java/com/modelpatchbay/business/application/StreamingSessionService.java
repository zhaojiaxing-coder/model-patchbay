package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.faq.FaqSource;
import com.modelpatchbay.business.domain.faq.FaqEvidence;
import com.modelpatchbay.business.domain.faq.FaqEvidencePolicy;
import com.modelpatchbay.business.domain.session.*;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.common.FieldNames;
import com.modelpatchbay.business.common.JsonFields;
import com.modelpatchbay.business.common.GatewayMetadataKeys;
import com.modelpatchbay.business.common.GatewayScopes;
import com.modelpatchbay.business.common.GatewayTask;
import com.modelpatchbay.business.common.RequiredField;
import com.modelpatchbay.business.common.MetadataKeys;
import com.modelpatchbay.business.common.RequestHash;
import com.modelpatchbay.business.common.Values;
import com.modelpatchbay.business.application.FaqService;
import com.modelpatchbay.business.infrastructure.gateway.GatewayException;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayMessage;
import com.modelpatchbay.business.infrastructure.gateway.stream.GatewayStream;
import com.modelpatchbay.business.infrastructure.gateway.stream.GatewayStreamClient;
import com.modelpatchbay.business.infrastructure.gateway.stream.GatewayStreamEvent;
import com.modelpatchbay.business.infrastructure.gateway.stream.GatewayStreamHandle;
import com.modelpatchbay.business.domain.intent.Action;
import com.modelpatchbay.business.domain.intent.IntentDecision;
import com.modelpatchbay.business.application.IntentPolicy;
import com.modelpatchbay.business.domain.intent.IssueType;
import com.modelpatchbay.business.api.session.SendMessageRequest;
import com.modelpatchbay.business.api.session.SendMessageResponse;
import com.modelpatchbay.business.infrastructure.session.mapper.MessageMapper;
import com.modelpatchbay.business.domain.ticket.TicketExtraction;
import com.modelpatchbay.business.application.TicketExtractor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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
    private final IntentPolicy intentPolicy;
    private final TicketExtractor ticketExtractor;
    private final FaqService faqService;
    private final GatewayStreamClient streamClient;
    private final MessageMapper messageMapper;
    private final ExecutorService executor;

    public StreamingSessionService(
            TurnService turnService,
            IntentPolicy intentPolicy,
            TicketExtractor ticketExtractor,
            FaqService faqService,
            GatewayStreamClient streamClient,
            MessageMapper messageMapper,
            ExecutorService executor
    ) {
        this.turnService = turnService;
        this.intentPolicy = intentPolicy;
        this.ticketExtractor = ticketExtractor;
        this.faqService = faqService;
        this.streamClient = streamClient;
        this.messageMapper = messageMapper;
        this.executor = executor;
    }

    protected SseEmitter newEmitter() {
        return new SseEmitter(0L);
    }

    public SseEmitter stream(String sessionId, SendMessageRequest request) {
        String idempotencyKey = request.getIdempotencyKey() == null
                ? sessionId + ":" + request.getTurnId()
                : request.getIdempotencyKey();
        String requestHash = RequestHash.sha256(
                request.getTurnId() + ":" + request.getContent()
        );
        TurnClaim claim = turnService.claim(
                sessionId,
                request.getTurnId(),
                idempotencyKey,
                requestHash,
                request.getContent()
        );
        SseEmitter emitter = newEmitter();
        if (claim.isReplay()) {
            sendDone(emitter, turnService.replay(claim.getTurn()));
            return emitter;
        }

        IntentDecision decision = intentPolicy.decide(request.getContent());
        FaqEvidence evidence = null;
        try {
            if (decision.getAction() == Action.ANSWER) {
                evidence = faqService.retrieve(request.getContent());
                decision = FaqEvidencePolicy.decide(decision, evidence, claim.isPreviousFaqMiss());
            }
        } catch (RuntimeException exception) {
            turnService.fail(sessionId, request.getTurnId(), claim.getTurn().getClaimToken());
            sendError(emitter, "FAQ_RETRIEVAL_FAILED", "资料检索失败，请稍后重试。", null);
            return emitter;
        }
        String businessTraceId = claim.getTurn().getBusinessTraceId();
        if (decision.getAction() != Action.ANSWER) {
            completeNonAnswer(
                    sessionId, request, decision, claim, requestHash,
                    businessTraceId, emitter
            );
            return emitter;
        }

        streamAnswer(sessionId, request, decision, claim, requestHash, businessTraceId, emitter, evidence);
        return emitter;
    }

    private void completeNonAnswer(
            String sessionId,
            SendMessageRequest request,
            IntentDecision decision,
            TurnClaim claim,
            String requestHash,
            String businessTraceId,
            SseEmitter emitter
    ) {
        Action effectiveAction = decision.getAction();
        String reply;
        boolean createTicket = false;
        boolean handoff = false;
        TicketExtraction extraction = null;

        switch (decision.getAction()) {
            case CLARIFY -> reply = clarifyText(decision);
            case DRAFT_TICKET -> {
                extraction = ticketExtractor.extract(
                        request.getContent(),
                        decision.getIssueType(),
                        decision.getRequiredFields()
                );
                if (!extraction.isComplete()) {
                    effectiveAction = Action.CLARIFY;
                    reply = clarifyText(decision);
                } else {
                    createTicket = true;
                    reply = "已为你创建草稿工单，请确认。";
                }
            }
            case HANDOFF -> {
                handoff = true;
                reply = FaqEvidencePolicy.NO_EVIDENCE.equals(decision.getReason())
                        ? FaqEvidencePolicy.HANDOFF_REPLY : "已为你转接人工客服，请稍候。";
            }
            case REFUSE -> reply = "这个问题超出当前服务范围。";
            default -> throw new IllegalStateException("unhandled action: " + decision.getAction());
        }

        TurnPersistCommand command = command(
                sessionId, request, effectiveAction, decision.getIssueType(), reply,
                null, businessTraceId, claim, createTicket, extraction, handoff
        );
        command.setDecisionReason(decision.getReason());
        command.setHandoffReason(decision.getReason());
        try {
            TurnPersistResult result = turnService.complete(
                    command, requestHash, claim.getTurn().getClaimToken()
            );
            var response = response(
                    sessionId, request, effectiveAction, reply, result,
                    businessTraceId, null
            );
            response.setDecisionReason(decision.getReason());
            sendDone(emitter, response);
        } catch (RuntimeException exception) {
            turnService.fail(sessionId, request.getTurnId(), claim.getTurn().getClaimToken());
            sendError(emitter, "TURN_PERSIST_FAILED", "cannot persist turn", null);
        }
    }

    private void streamAnswer(
            String sessionId,
            SendMessageRequest request,
            IntentDecision decision,
            TurnClaim claim,
            String requestHash,
            String businessTraceId,
            SseEmitter emitter,
            FaqEvidence evidence
    ) {
        AtomicBoolean terminal = new AtomicBoolean(false);
        AtomicReference<GatewayStreamHandle> handleRef = new AtomicReference<>();
        AtomicReference<GatewayStream> streamRef = new AtomicReference<>();
        emitter.onCompletion(() -> closeAndFail(
                handleRef, streamRef, terminal, sessionId, request, claim
        ));
        emitter.onTimeout(() -> closeAndFail(
                handleRef, streamRef, terminal, sessionId, request, claim
        ));
        emitter.onError(error -> closeAndFail(
                handleRef, streamRef, terminal, sessionId, request, claim
        ));

        executor.submit(() -> {
            GatewayStreamHandle handle = null;
            GatewayStream stream = null;
            try {
                GatewayChatRequest gatewayRequest = gatewayRequest(
                        sessionId, request, decision, evidence.prompt()
                );
                gatewayRequest.setStream(true);
                handle = streamClient.open(gatewayRequest);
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
                String gatewayRequestId = null;
                boolean sawDone = false;
                while (stream.hasNext()) {
                    GatewayStreamEvent event = stream.next();
                    if ("delta".equals(event.getKind())) {
                        if (event.getContent() != null) {
                            content.append(event.getContent());
                            emitter.send(SseEmitter.event()
                                    .name("delta")
                                    .data(Map.of(JsonFields.CONTENT, event.getContent())));
                        }
                    } else if ("done".equals(event.getKind())) {
                        sawDone = true;
                        gatewayRequestId = event.getRequestId();
                        if (event.isIncomplete()) {
                            failIncomplete(emitter, terminal, sessionId, request, claim,
                                    content.toString(), "STREAM_INCOMPLETE");
                        } else {
                            completeAnswer(
                                    emitter, terminal, sessionId, request, claim,
                                    requestHash, businessTraceId,
                                    content.toString(), gatewayRequestId, evidence.sources(), decision.getReason()
                            );
                        }
                        break;
                    } else if ("error".equals(event.getKind())) {
                        sawDone = true;
                        failIncomplete(emitter, terminal, sessionId, request, claim,
                                content.toString(), event.getCode() == null
                                        ? "GATEWAY_STREAM_ERROR" : event.getCode());
                        break;
                    }
                }
                if (!sawDone) {
                    failIncomplete(emitter, terminal, sessionId, request, claim,
                            content.toString(), "STREAM_INCOMPLETE");
                }
            } catch (Exception exception) {
                if (exception instanceof GatewayException gateway && gateway.isPaymentCard()) {
                    if (terminal.compareAndSet(false, true)) {
                        turnService.failPaymentCard(claim.getTurn(), gateway.getRequestId());
                        sendError(emitter, gateway.getCode(), gateway.getMessage(), gateway.getRequestId());
                    }
                    return;
                }
                if (!terminal.get()) {
                    log.error("streaming answer failed", exception);
                }
                failIncomplete(emitter, terminal, sessionId, request, claim,
                        "", "GATEWAY_STREAM_ERROR");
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
            String sessionId,
            SendMessageRequest request,
            TurnClaim claim,
            String requestHash,
            String businessTraceId,
            String reply,
            String gatewayRequestId,
            List<FaqSource> sources,
            String decisionReason
    ) {
        if (!terminal.compareAndSet(false, true)) {
            return;
        }
        try {
            TurnPersistCommand command = command(
                    sessionId, request, Action.ANSWER, IssueType.FAQ.value(), reply,
                    gatewayRequestId, businessTraceId, claim, false, null, false
            );
            command.setSources(sources);
            command.setDecisionReason(decisionReason);
            TurnPersistResult result = turnService.complete(
                    command, requestHash, claim.getTurn().getClaimToken()
            );
            var response = response(sessionId, request, Action.ANSWER, reply, result,
                    businessTraceId, gatewayRequestId);
            response.setSources(sources);
            response.setDecisionReason(decisionReason);
            sendDone(emitter, response);
        } catch (RuntimeException exception) {
            turnService.fail(sessionId, request.getTurnId(), claim.getTurn().getClaimToken());
            sendFailure(emitter, "TURN_PERSIST_FAILED");
        }
    }

    private void failIncomplete(
            SseEmitter emitter,
            AtomicBoolean terminal,
            String sessionId,
            SendMessageRequest request,
            TurnClaim claim,
            String partial,
            String code
    ) {
        if (!terminal.compareAndSet(false, true)) {
            return;
        }
        turnService.fail(sessionId, request.getTurnId(), claim.getTurn().getClaimToken());
        sendFailure(emitter, code);
    }

    private void sendFailure(SseEmitter emitter, String code) {
        sendError(emitter, code, "stream did not complete", null);
    }

    private void closeAndFail(
            AtomicReference<GatewayStreamHandle> handleRef,
            AtomicReference<GatewayStream> streamRef,
            AtomicBoolean terminal,
            String sessionId,
            SendMessageRequest request,
            TurnClaim claim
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
            turnService.fail(sessionId, request.getTurnId(), claim.getTurn().getClaimToken());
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

    private GatewayChatRequest gatewayRequest(
            String sessionId,
            SendMessageRequest request,
            IntentDecision decision,
            String faqContext
    ) {
        GatewayChatRequest gatewayRequest = new GatewayChatRequest();
        List<GatewayMessage> messages = new ArrayList<>();
        if (!faqContext.isBlank()) {
            messages.add(new GatewayMessage(MessageRole.SYSTEM.value(), faqContext));
        }
        messages.addAll(history(sessionId, request.getTurnId()));
        gatewayRequest.setMessages(messages);
        gatewayRequest.getMetadata().put(
                GatewayMetadataKeys.TASK,
                GatewayTask.valueOf(decision.getTask().toUpperCase()).value()
        );
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.SCOPE, GatewayScopes.BUSINESS);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.SESSION_ID, sessionId);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.TURN_ID, request.getTurnId());
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.MAX_OUTPUT_TOKENS, 256);
        return gatewayRequest;
    }

    private List<GatewayMessage> history(String sessionId, Integer currentTurn) {
        List<MessageEntity> messages = messageMapper.selectList(
                Wrappers.<MessageEntity>lambdaQuery()
                        .eq(MessageEntity::getSessionId, sessionId)
                        .orderByAsc(MessageEntity::getTurnId)
                        .orderByAsc(MessageEntity::getId)
        );
        return GatewayHistory.messages(messages, currentTurn);
    }

    private TurnPersistCommand command(
            String sessionId,
            SendMessageRequest request,
            Action action,
            String issueType,
            String reply,
            String gatewayRequestId,
            String businessTraceId,
            TurnClaim claim,
            boolean createTicket,
            TicketExtraction extraction,
            boolean handoff
    ) {
        TurnPersistCommand command = new TurnPersistCommand();
        command.setSessionId(sessionId);
        command.setTurnId(request.getTurnId());
        command.setUserContent(request.getContent());
        command.setAction(action.name());
        command.setIssueType(issueType);
        command.setReply(reply);
        command.setGatewayRequestId(gatewayRequestId);
        command.setBusinessTraceId(businessTraceId);
        command.setIdempotencyKey(claim.getTurn().getIdempotencyKey());
        command.setCreateTicket(createTicket);
        command.setTicketFields(extraction == null ? null : extraction.getFields());
        command.setHandoff(handoff);
        command.setHandoffReason("stream");
        return command;
    }

    private SendMessageResponse response(
            String sessionId,
            SendMessageRequest request,
            Action action,
            String reply,
            TurnPersistResult result,
            String businessTraceId,
            String gatewayRequestId
    ) {
        SendMessageResponse response = new SendMessageResponse();
        response.setSessionId(sessionId);
        response.setTurnId(request.getTurnId());
        response.setAction(action.name());
        response.setReply(reply);
        response.setSessionStatus(result.getSessionStatus());
        response.setTicketCount(result.getTicketCount());
        response.setTicketId(result.getTicketId());
        response.setTicketFields(result.getTicketFields());
        response.setHandoffState(result.getHandoffState());
        response.setBusinessTraceId(businessTraceId);
        response.setGatewayRequestId(gatewayRequestId);
        return response;
    }

    private String clarifyText(IntentDecision decision) {
        if (FaqEvidencePolicy.NO_EVIDENCE.equals(decision.getReason())) return FaqEvidencePolicy.CLARIFY_REPLY;
        if (decision.getRequiredFields().contains(RequiredField.ORDER_ID.value())) {
            return "请提供订单号，我帮你处理。";
        }
        if (decision.getRequiredFields().contains(RequiredField.SUMMARY.value())) {
            return "请补充具体问题和错误信息。";
        }
        return "请补充更多信息。";
    }
}
