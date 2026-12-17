package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.gateway.stream.GatewayStream;
import com.modelpatchbay.business.gateway.stream.GatewayStreamHandle;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** One terminal owner per reply. Cancellation can race either upstream acquisition. */
final class StreamLifecycle {
    private final AtomicBoolean terminal = new AtomicBoolean();
    private final AtomicReference<GatewayStreamHandle> handle = new AtomicReference<>();
    private final AtomicReference<GatewayStream> stream = new AtomicReference<>();
    private final Runnable fail;

    StreamLifecycle(SseEmitter emitter, Runnable fail) {
        this.fail = fail;
        emitter.onCompletion(this::cancel);
        emitter.onTimeout(this::cancel);
        emitter.onError(error -> cancel());
    }

    void attach(GatewayStreamHandle upstream) {
        handle.set(upstream);
    }

    void attach(GatewayStream body) {
        stream.set(body);
    }

    boolean ended() {
        return terminal.get();
    }

    boolean takeTerminal() {
        return terminal.compareAndSet(false, true);
    }

    void detach() {
        stream.set(null);
        handle.set(null);
    }

    private void cancel() {
        GatewayStreamHandle upstream = handle.getAndSet(null);
        if (upstream != null) upstream.cancel();
        GatewayStream body = stream.getAndSet(null);
        if (body != null) body.close();
        if (takeTerminal()) fail.run();
    }
}
