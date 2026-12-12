package com.modelpatchbay.business.infrastructure.gateway;

import java.time.Duration;
import lombok.Getter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@ConfigurationProperties(prefix = "model-patchbay.gateway")
public class GatewayProperties {

    private final String baseUrl;
    private final Duration connectTimeout;
    private final Duration readTimeout;

    public GatewayProperties(
            String baseUrl,
            Duration connectTimeout,
            Duration readTimeout
    ) {
        this.baseUrl = (baseUrl == null || baseUrl.isBlank())
                ? "http://127.0.0.1:8000"
                : baseUrl;
        this.connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
        this.readTimeout = readTimeout == null ? Duration.ofSeconds(60) : readTimeout;
    }
}
