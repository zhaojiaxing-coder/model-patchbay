package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.faq.FaqEvidence;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.common.RequestHash;
import com.modelpatchbay.business.common.GatewayMetadataKeys;
import com.modelpatchbay.business.common.GatewayScopes;
import com.modelpatchbay.business.common.GatewayTask;
import com.modelpatchbay.business.domain.session.MessageEntity;
import com.modelpatchbay.business.domain.session.MessageRole;
import com.modelpatchbay.business.api.session.SendMessageRequest;
import com.modelpatchbay.business.domain.intent.IntentDecision;
import com.modelpatchbay.business.infrastructure.gateway.GatewayClient;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatResponse;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayMessage;
import com.modelpatchbay.business.infrastructure.session.mapper.MessageMapper;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Builds and sends the outbound gateway request for a chat turn. */
@Service
public class GatewayChatService {

    private final MessageMapper messageMapper;
    private final FaqService faqService;
    private final GatewayClient gatewayClient;

    public GatewayChatService(
            MessageMapper messageMapper,
            FaqService faqService,
            GatewayClient gatewayClient
    ) {
        this.messageMapper = messageMapper;
        this.faqService = faqService;
        this.gatewayClient = gatewayClient;
    }

    public record Answer(GatewayChatResponse response, FaqEvidence evidence) { }

    public FaqEvidence evidence(String content) { return faqService.retrieve(content); }

    public Answer chat(
            String sessionId,
            SendMessageRequest request,
            IntentDecision decision,
            String idempotencyKey,
            FaqEvidence evidence
    ) {
        GatewayChatRequest gatewayRequest = new GatewayChatRequest();
        gatewayRequest.setStream(false);
        List<GatewayMessage> messages = new ArrayList<>();
        String faqContext = evidence.prompt();
        if (!faqContext.isBlank()) {
            messages.add(new GatewayMessage(MessageRole.SYSTEM.value(), faqContext));
        }
        List<MessageEntity> history = messageMapper.selectList(
                Wrappers.<MessageEntity>lambdaQuery()
                        .eq(MessageEntity::getSessionId, sessionId)
                        .orderByAsc(MessageEntity::getTurnId)
                        .orderByAsc(MessageEntity::getId)
        );
        messages.addAll(GatewayHistory.messages(history, request.getTurnId()));
        gatewayRequest.setMessages(messages);
        gatewayRequest.getMetadata().put(
                GatewayMetadataKeys.TASK,
                GatewayTask.valueOf(decision.getTask().toUpperCase()).value()
        );
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.SCOPE, GatewayScopes.BUSINESS);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.SESSION_ID, sessionId);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.TURN_ID, request.getTurnId());
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.IDEMPOTENCY_KEY,
                "business:" + RequestHash.sha256(sessionId + ":" + request.getTurnId() + ":" + idempotencyKey));
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.MAX_OUTPUT_TOKENS, 256);
        return new Answer(gatewayClient.chat(gatewayRequest), evidence);
    }
}
