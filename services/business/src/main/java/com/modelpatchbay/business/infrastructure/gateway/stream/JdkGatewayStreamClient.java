package com.modelpatchbay.business.infrastructure.gateway.stream;

import com.modelpatchbay.business.infrastructure.gateway.GatewayException;
import com.modelpatchbay.business.infrastructure.gateway.GatewayProperties;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatRequest;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class JdkGatewayStreamClient implements GatewayStreamClient {

    private final HttpClient httpClient;
    private final String baseUrl;
    private final ObjectMapper objectMapper;

    public JdkGatewayStreamClient(
            GatewayProperties properties,
            ObjectMapper objectMapper
    ) {
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.getConnectTimeout())
                .build();
        this.baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        this.objectMapper = objectMapper;
    }

    @Override
    public GatewayStreamHandle open(GatewayChatRequest request) {
        String body;
        try {
            body = objectMapper.writeValueAsString(request);
        } catch (JacksonException exception) {
            throw new GatewayException(
                    500, "GATEWAY_REQUEST_SERIALIZATION_FAILED",
                    "cannot serialize gateway request", exception
            );
        }

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1/chat/completions"))
                .timeout(java.time.Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        CompletableFuture<HttpResponse<InputStream>> future = httpClient.sendAsync(
                httpRequest,
                HttpResponse.BodyHandlers.ofInputStream()
        );
        return new JdkGatewayStreamHandle(future, objectMapper);
    }
}
