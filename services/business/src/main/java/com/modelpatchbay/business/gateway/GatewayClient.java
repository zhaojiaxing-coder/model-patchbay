package com.modelpatchbay.business.gateway;

import com.modelpatchbay.business.gateway.api.GatewayChatRequest;
import com.modelpatchbay.business.gateway.api.GatewayChatResponse;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class GatewayClient {

    private final RestClient restClient;

    public GatewayClient(RestClient.Builder builder, GatewayProperties properties) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout((int) properties.getConnectTimeout().toMillis());
        requestFactory.setReadTimeout((int) properties.getReadTimeout().toMillis());
        this.restClient = builder
                .baseUrl(properties.getBaseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    public GatewayChatResponse chat(GatewayChatRequest request) {
        try {
            return restClient.post()
                    .uri("/v1/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(GatewayChatResponse.class);
        } catch (RestClientResponseException exception) {
            throw new GatewayException(
                    exception.getStatusCode().value(),
                    "GATEWAY_HTTP_ERROR",
                    exception.getResponseBodyAsString(),
                    exception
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
}
