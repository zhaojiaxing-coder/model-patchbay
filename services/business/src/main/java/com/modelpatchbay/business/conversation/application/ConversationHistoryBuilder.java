package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest.GatewayMessage;

import java.util.List;
import java.util.Objects;

/** Shared outbound history policy for ordinary and streaming requests. */
final class ConversationHistoryBuilder {
    private ConversationHistoryBuilder() {}

    static List<GatewayMessage> messages(List<MessageEntity> history, Integer currentTurn) {
        return history.stream()
                .map(
                        message ->
                                new GatewayMessage(
                                        message.getRole(),
                                        Objects.equals(message.getTurnId(), currentTurn)
                                                ? message.getContent()
                                                : maskHistoricalDigits(message.getContent())))
                .toList();
    }

    private static String maskHistoricalDigits(String content) {
        // Old turns are immutable. Mask every decimal digit, including split card numbers,
        // so old local actions and pre-guardrail answers cannot poison future requests.
        StringBuilder masked = new StringBuilder();
        content.codePoints()
                .forEach(
                        codePoint ->
                                masked.appendCodePoint(
                                        Character.isDigit(codePoint) ? '*' : codePoint));
        return masked.toString();
    }
}
