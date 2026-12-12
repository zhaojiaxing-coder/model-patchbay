package com.modelpatchbay.business.gateway.web;

import com.modelpatchbay.business.gateway.GatewayClient;
import com.modelpatchbay.business.shared.web.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/traces")
public class GatewayTraceController {

    private final GatewayClient gatewayClient;

    public GatewayTraceController(GatewayClient gatewayClient) {
        this.gatewayClient = gatewayClient;
    }

    @GetMapping("/{requestId}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String requestId) {
        return ApiResponse.ok(gatewayClient.trace(requestId));
    }
}
