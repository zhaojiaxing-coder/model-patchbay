package com.modelpatchbay.business.conversation.contract;

public record CreateSessionRequest(String idempotencyKey, String inputHash) {
}
