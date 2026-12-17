package com.modelpatchbay.business.ticket.application;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

@Component
@RequiredArgsConstructor
final class TicketFieldsCodec {
    private final ObjectMapper objectMapper;

    String toJson(Map<String, Object> values) {
        try {
            return objectMapper.writeValueAsString(values);
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot serialize ticket fields", exception);
        }
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot parse ticket fields", exception);
        }
    }
}
