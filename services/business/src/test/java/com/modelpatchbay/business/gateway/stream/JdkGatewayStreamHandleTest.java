package com.modelpatchbay.business.infrastructure.gateway.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class JdkGatewayStreamHandleTest {

    @Test
    void cancelBeforeStreamClosesArrivedResponseBody() {
        TrackingInputStream body = new TrackingInputStream();
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(body);

        JdkGatewayStreamHandle handle = new JdkGatewayStreamHandle(
                CompletableFuture.completedFuture(response),
                JsonMapper.builder().build()
        );
        handle.cancel();

        assertThat(body.closed).isTrue();
    }

    @Test
    void closeUnblocksReaderWaitingForUpstream() throws Exception {
        BlockingInputStream input = new BlockingInputStream();
        GatewayStream stream = new GatewayStream(input, JsonMapper.builder().build());
        Thread reader = new Thread(() -> {
            try {
                stream.hasNext();
            } catch (RuntimeException ignored) {
                // closing the stream may surface an upstream read error
            }
        });
        reader.start();
        assertThat(input.blocked.await(1, TimeUnit.SECONDS)).isTrue();

        stream.close();
        reader.join(1000);

        assertThat(reader.isAlive()).isFalse();
    }

    private static final class TrackingInputStream extends ByteArrayInputStream {

        private boolean closed;

        private TrackingInputStream() {
            super(new byte[0]);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    private static final class BlockingInputStream extends InputStream {

        private final CountDownLatch blocked = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public int read() throws IOException {
            awaitRelease();
            return -1;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            awaitRelease();
            return -1;
        }

        @Override
        public void close() {
            released.countDown();
        }

        private void awaitRelease() {
            blocked.countDown();
            try {
                released.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
