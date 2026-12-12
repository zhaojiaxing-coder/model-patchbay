package com.modelpatchbay.business.conversation.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageRole;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.gateway.GatewayClient;
import com.modelpatchbay.business.gateway.MetadataKeys;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.gateway.dto.GatewayChatResponse;
import com.modelpatchbay.business.gateway.dto.GatewayMessage;
import com.modelpatchbay.business.shared.RequestHash;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Builds and sends the outbound gateway request for a chat turn. */
@Service
public class GatewayChatService {

    private final MessageMapper messageMapper;
    private final GatewayClient gatewayClient;

    public GatewayChatService(MessageMapper messageMapper, GatewayClient gatewayClient) {
        this.messageMapper = messageMapper;
        this.gatewayClient = gatewayClient;
    }

    GatewayChatResponse chat(TurnWorkflow.Answer answer) {
        var request = request(answer, false);
        var turn = answer.turn();
        String key = turn.getSessionId() + ":" + turn.getTurnId() + ":" + turn.getIdempotencyKey();
        request.getMetadata().put(MetadataKeys.IDEMPOTENCY_KEY, "business:" + RequestHash.sha256(key));
        return gatewayClient.chat(request);
    }

    GatewayChatRequest streamRequest(TurnWorkflow.Answer answer) {
        return request(answer, true);
    }

    private GatewayChatRequest request(TurnWorkflow.Answer answer, boolean stream) {
        var turn = answer.turn();
        String sessionId = turn.getSessionId();
        GatewayChatRequest gatewayRequest = new GatewayChatRequest();
        gatewayRequest.setStream(stream);
        List<GatewayMessage> messages = new ArrayList<>();
        String faqContext = answer.evidence().prompt();
        if (!faqContext.isBlank()) {
            messages.add(new GatewayMessage(MessageRole.SYSTEM.value(), faqContext));
        }
        List<MessageEntity> history = messageMapper.selectList(
                Wrappers.<MessageEntity>lambdaQuery()
                        .eq(MessageEntity::getSessionId, sessionId)
                        .orderByAsc(MessageEntity::getTurnId)
                        .orderByAsc(MessageEntity::getId)
        );
        messages.addAll(GatewayHistory.messages(history, turn.getTurnId()));
        gatewayRequest.setMessages(messages);
        gatewayRequest.getMetadata().put(
                MetadataKeys.TASK,
                answer.decision().getTask()
        );
        gatewayRequest.getMetadata().put(MetadataKeys.SCOPE, MetadataKeys.BUSINESS_SCOPE);
        gatewayRequest.getMetadata().put(MetadataKeys.SESSION_ID, sessionId);
        gatewayRequest.getMetadata().put(MetadataKeys.TURN_ID, turn.getTurnId());
        gatewayRequest.getMetadata().put(MetadataKeys.MAX_OUTPUT_TOKENS, 256);
        return gatewayRequest;
    }
}
