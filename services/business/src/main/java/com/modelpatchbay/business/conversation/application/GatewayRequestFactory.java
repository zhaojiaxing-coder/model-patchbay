package com.modelpatchbay.business.conversation.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageEntity.MessageRole;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.gateway.GatewayMetadataKeys;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest.GatewayMessage;
import com.modelpatchbay.business.shared.RequestHash;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** Builds both gateway requests from the same evidence and conversation history. */
@Component
@RequiredArgsConstructor
public class GatewayRequestFactory {

    private static final int MAX_OUTPUT_TOKENS = 256;
    private final MessageMapper messageMapper;

    GatewayChatRequest chatRequest(MessageWorkflow.GatewayAnswer answer) {
        var request = request(answer, false);
        var turn = answer.getTurn();
        String key = turn.getSessionId() + ":" + turn.getTurnId() + ":" + turn.getIdempotencyKey();
        request.getMetadata()
                .put(GatewayMetadataKeys.IDEMPOTENCY_KEY, "business:" + RequestHash.sha256(key));
        return request;
    }

    GatewayChatRequest streamRequest(MessageWorkflow.GatewayAnswer answer) {
        return request(answer, true);
    }

    private GatewayChatRequest request(MessageWorkflow.GatewayAnswer answer, boolean stream) {
        var turn = answer.getTurn();
        String sessionId = turn.getSessionId();
        GatewayChatRequest gatewayRequest = new GatewayChatRequest();
        gatewayRequest.setStream(stream);
        List<GatewayMessage> messages = new ArrayList<>();
        String faqContext = answer.getEvidence().getPrompt();
        if (!faqContext.isBlank()) {
            messages.add(new GatewayMessage(MessageRole.SYSTEM.value(), faqContext));
        }
        List<MessageEntity> history =
                messageMapper.selectList(
                        Wrappers.<MessageEntity>lambdaQuery()
                                .eq(MessageEntity::getSessionId, sessionId)
                                .orderByAsc(MessageEntity::getTurnId)
                                .orderByAsc(MessageEntity::getId));
        messages.addAll(ConversationHistoryBuilder.messages(history, turn.getTurnId()));
        gatewayRequest.setMessages(messages);
        gatewayRequest
                .getMetadata()
                .put(GatewayMetadataKeys.TASK, answer.getDecision().getTask().value());
        gatewayRequest
                .getMetadata()
                .put(GatewayMetadataKeys.SCOPE, GatewayMetadataKeys.BUSINESS_SCOPE);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.SESSION_ID, sessionId);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.TURN_ID, turn.getTurnId());
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.MAX_OUTPUT_TOKENS, MAX_OUTPUT_TOKENS);
        return gatewayRequest;
    }
}
