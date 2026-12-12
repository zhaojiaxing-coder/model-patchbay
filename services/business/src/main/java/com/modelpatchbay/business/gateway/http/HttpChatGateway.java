package com.modelpatchbay.business.gateway.http;

import com.modelpatchbay.business.gateway.GatewayClient;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.gateway.GatewayProperties;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.gateway.dto.GatewayChatResponse;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.ObjectMapper;

@Component
public class HttpChatGateway implements GatewayClient {

    private final RestClient restClient;

    private final ObjectMapper mapper;

    public HttpChatGateway(RestClient.Builder builder, GatewayProperties properties, ObjectMapper mapper) {
        this.mapper = mapper;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout((int) properties.getConnectTimeout().toMillis());
        requestFactory.setReadTimeout((int) properties.getReadTimeout().toMillis());
        this.restClient = builder
                .baseUrl(properties.getBaseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public GatewayChatResponse chat(GatewayChatRequest request) {
        try {
            return restClient.post()
                    .uri("/v1/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(GatewayChatResponse.class);
        } catch (RestClientResponseException exception) {
            var headers = exception.getResponseHeaders();
            throw GatewayException.httpError(
                    exception.getStatusCode().value(), exception.getResponseBodyAsString(),
                    headers == null ? null : headers.getFirst(GatewayException.REQUEST_ID_HEADER),
                    mapper, exception
            );
        } catch (ResourceAccessException exception) {
            throw new GatewayException(
                    504,
                    "GATEWAY_TIMEOUT",
                    exception.getMessage(),
                    exception
            );
        }
    }

    @Override
    public Map<String, Object> trace(String requestId) {
        try {
            return restClient.get()
                    .uri("/v1/traces/{requestId}", requestId)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
        } catch (RestClientResponseException exception) {
            throw new GatewayException(
                    exception.getStatusCode().value(),
                    "GATEWAY_TRACE_ERROR",
                    exception.getResponseBodyAsString(),
                    exception
            );
        } catch (ResourceAccessException exception) {
            throw new GatewayException(
                    504, "GATEWAY_TIMEOUT", exception.getMessage(), exception
            );
        }
    }
}
