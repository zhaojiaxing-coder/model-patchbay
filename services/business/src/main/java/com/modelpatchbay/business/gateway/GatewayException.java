package com.modelpatchbay.business.gateway;

import lombok.Getter;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Getter
public class GatewayException extends RuntimeException {

    public static final String RECONCILIATION_REQUIRED = "reconciliation_required";
    public static final String PAYMENT_CARD = "guardrail_payment_card";
    public static final String REQUEST_ID_HEADER = "X-Request-ID";

    private final String requestId;
    private final int statusCode;
    private final String code;

    public GatewayException(int statusCode, String code, String message, Throwable cause) {
        this(statusCode, code, message, cause, null);
    }

    private GatewayException(
            int statusCode, String code, String message, Throwable cause, String requestId) {
        super(message, cause);
        this.requestId = requestId;
        this.statusCode = statusCode;
        this.code = code;
    }

    public static GatewayException httpError(
            int status, String body, String requestId, ObjectMapper mapper, Throwable cause) {
        if (status == 409) {
            try {
                if (RECONCILIATION_REQUIRED.equals(
                                mapper.readTree(body).path("detail").asString(null))
                        && requestId != null
                        && requestId.matches("[A-Za-z0-9._:-]{1,128}")) {
                    return new GatewayException(
                            409,
                            RECONCILIATION_REQUIRED,
                            "pending reconciliation",
                            null,
                            requestId);
                }
            } catch (JacksonException ignored) {
                // Unknown conflicts remain retryable.
            }
        }
        if (status == 422) {
            try {
                if (PAYMENT_CARD.equals(mapper.readTree(body).path("detail").asString(null))) {
                    String trace =
                            requestId != null && requestId.matches("[A-Za-z0-9._:-]{1,64}")
                                    ? requestId
                                    : null;
                    return new GatewayException(status, PAYMENT_CARD, "请删除银行卡号后重试", null, trace);
                }
            } catch (JacksonException ignored) {
                // A malformed validation response must not unlock edits.
            }
        }
        return new GatewayException(status, "GATEWAY_HTTP_ERROR", "gateway request failed", cause);
    }

    public boolean isPaymentCard() {
        return statusCode == 422 && PAYMENT_CARD.equals(code);
    }
}
