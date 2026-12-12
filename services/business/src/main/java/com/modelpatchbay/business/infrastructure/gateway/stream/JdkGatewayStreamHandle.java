package com.modelpatchbay.business.infrastructure.gateway.stream;

import com.modelpatchbay.business.infrastructure.gateway.GatewayException;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.ObjectMapper;

public class JdkGatewayStreamHandle implements GatewayStreamHandle {

    private final CompletableFuture<HttpResponse<InputStream>> future;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile HttpResponse<InputStream> response;
    private volatile GatewayStream stream;

    public JdkGatewayStreamHandle(
            CompletableFuture<HttpResponse<InputStream>> future,
            ObjectMapper objectMapper
    ) {
        this.future = future;
        this.objectMapper = objectMapper;
        future.thenAccept(value -> {
            response = value;
            if (closed.get()) {
                closeQuietly(value.body());
            }
        });
    }

    @Override
    public GatewayStream stream() {
        try {
            HttpResponse<InputStream> current = future.get(120, TimeUnit.SECONDS);
            response = current;
            if (closed.get()) {
                closeQuietly(current.body());
                throw cancelled();
            }
            if (current.statusCode() >= 400) {
                String errorBody;
                try {
                    errorBody = new String(
                            current.body().readAllBytes(),
                            StandardCharsets.UTF_8
                    );
                } catch (IOException exception) {
                    if (closed.get()) {
                        throw cancelled();
                    }
                    throw new GatewayException(
                            504, "GATEWAY_TIMEOUT", "cannot read gateway error", exception
                    );
                } finally {
                    closeQuietly(current.body());
                }
                throw GatewayException.httpError(
                        current.statusCode(), errorBody,
                        current.headers().firstValue(GatewayException.REQUEST_ID_HEADER).orElse(null),
                        objectMapper, null
                );
            }
            GatewayStream result = new GatewayStream(current.body(), objectMapper);
            stream = result;
            if (closed.get()) {
                result.close();
                throw cancelled();
            }
            return result;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new GatewayException(
                    504, "GATEWAY_TIMEOUT", "gateway stream interrupted", exception
            );
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof GatewayException gatewayException) {
                throw gatewayException;
            }
            throw new GatewayException(
                    504, "GATEWAY_TIMEOUT", "gateway stream failed", exception
            );
        } catch (TimeoutException exception) {
            cancel();
            throw new GatewayException(
                    504, "GATEWAY_TIMEOUT", "gateway stream timed out", exception
            );
        } catch (CancellationException exception) {
            throw cancelled();
        }
    }

    @Override
    public void cancel() {
        closed.set(true);
        future.cancel(true);
        HttpResponse<InputStream> current = response;
        if (current != null) {
            closeQuietly(current.body());
        }
        GatewayStream active = stream;
        if (active != null) {
            active.close();
        }
    }

    @Override
    public void close() {
        cancel();
    }

    private void closeQuietly(InputStream input) {
        try {
            input.close();
        } catch (IOException ignored) {
            // closing a cancelled upstream is best effort
        }
    }

    private GatewayException cancelled() {
        return new GatewayException(
                499, "STREAM_CANCELLED", "gateway stream was cancelled", null
        );
    }
}
