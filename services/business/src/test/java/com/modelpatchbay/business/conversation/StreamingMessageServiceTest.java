package com.modelpatchbay.business.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.modelpatchbay.business.conversation.application.GatewayRequestFactory;
import com.modelpatchbay.business.conversation.application.MessageWorkflow;
import com.modelpatchbay.business.conversation.application.StreamingMessageService;
import com.modelpatchbay.business.conversation.application.StreamingMessageServiceImpl;
import com.modelpatchbay.business.conversation.application.TurnTransactionService;
import com.modelpatchbay.business.conversation.application.TurnTransactionService.TurnClaimResult;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.faq.FaqService;
import com.modelpatchbay.business.faq.FaqServiceImpl;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.gateway.stream.GatewayStream;
import com.modelpatchbay.business.gateway.stream.GatewayStreamClient;
import com.modelpatchbay.business.gateway.stream.GatewayStreamHandle;
import com.modelpatchbay.business.intent.IntentPolicy;
import com.modelpatchbay.business.ticket.model.TicketExtractor;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

class StreamingMessageServiceTest {
    private static final FaqService faqService = new FaqServiceImpl();
    private final TurnTransactionService turnService = mock(TurnTransactionService.class);
    private final RecordingStreamClient client = new RecordingStreamClient();
    private final RecordingSseEmitter emitter = new RecordingSseEmitter();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final SendMessageRequest request = new SendMessageRequest();
    private StreamingMessageService service;

    @AfterAll
    static void closeFaq() throws Exception {
        faqService.close();
    }

    @AfterEach
    void stopExecutor() {
        executor.shutdownNow();
    }

    @BeforeEach
    void prepareTurn() {
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(messageMapper.selectList(any())).thenReturn(List.of());

        TurnEntity turn = new TurnEntity();
        turn.setSessionId("s1");
        turn.setTurnId(1);
        turn.setIdempotencyKey("key-1");
        turn.setRequestHash("hash-1");
        turn.setClaimToken("token-1");
        turn.setBusinessTraceId("trace-1");
        TurnClaimResult claim = TurnClaimResult.claimed(turn);
        when(turnService.claim(anyString(), anyInt(), anyString(), anyString())).thenReturn(claim);

        service =
                new StreamingMessageServiceImpl(
                        turnService,
                        new MessageWorkflow(
                                turnService, new IntentPolicy(), new TicketExtractor(), faqService),
                        new GatewayRequestFactory(messageMapper),
                        client,
                        executor) {
                    @Override
                    protected SseEmitter newEmitter() {
                        return emitter;
                    }
                };
        request.setTurnId(1);
        request.setContent("退款多久到账？");
    }

    @Test
    void cancelAfterCompleteOwnsTerminalDoesNotFail() throws Exception {
        client.releaseOpen.countDown();
        CountDownLatch completeStarted = new CountDownLatch(1);
        CountDownLatch releaseComplete = new CountDownLatch(1);
        SendMessageResponse result = new SendMessageResponse();
        result.setSessionStatus("ACTIVE");
        result.setTicketCount(0);
        result.setHandoffState("none");
        when(turnService.complete(any(), anyString(), anyString()))
                .thenAnswer(
                        invocation -> {
                            completeStarted.countDown();
                            assertThat(releaseComplete.await(5, TimeUnit.SECONDS)).isTrue();
                            return result;
                        });

        service.stream("s1", request);
        assertThat(completeStarted.await(1, TimeUnit.SECONDS)).isTrue();

        emitter.triggerCompletion();
        releaseComplete.countDown();

        executor.shutdown();
        assertThat(executor.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        verify(turnService).complete(any(), anyString(), anyString());
        verify(turnService, never()).fail(anyString(), anyInt(), anyString());
    }

    @Test
    void cancelBeforeUpstreamOpensDoesNotCompleteTurn() throws Exception {
        assertThat(service.stream("s1", request)).isSameAs(emitter);
        assertThat(client.openStarted.await(1, TimeUnit.SECONDS)).isTrue();

        emitter.triggerCompletion();
        client.releaseOpen.countDown();

        verify(turnService, timeout(2000)).fail(eq("s1"), eq(1), eq("token-1"));
        executor.shutdown();
        assertThat(executor.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        verify(turnService, never()).complete(any(), anyString(), anyString());
        assertThat(client.opened.get()).isTrue();
    }

    private static final class RecordingSseEmitter extends SseEmitter {

        private Runnable completion;

        @Override
        public void onCompletion(Runnable callback) {
            this.completion = callback;
            super.onCompletion(callback);
        }

        void triggerCompletion() {
            if (completion != null) {
                completion.run();
            }
        }
    }

    private static final class RecordingStreamClient implements GatewayStreamClient {

        private final CountDownLatch openStarted = new CountDownLatch(1);
        private final CountDownLatch releaseOpen = new CountDownLatch(1);
        private final AtomicBoolean opened = new AtomicBoolean(false);

        @Override
        public GatewayStreamHandle open(GatewayChatRequest request) {
            return new RecordingHandle(openStarted, releaseOpen, opened);
        }
    }

    private static final class RecordingHandle implements GatewayStreamHandle {

        private final CountDownLatch releaseOpen;
        private final AtomicBoolean opened;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        private final CountDownLatch openStarted;

        private RecordingHandle(
                CountDownLatch openStarted, CountDownLatch releaseOpen, AtomicBoolean opened) {
            this.openStarted = openStarted;
            this.releaseOpen = releaseOpen;
            this.opened = opened;
        }

        @Override
        public GatewayStream stream() {
            try {
                openStarted.countDown();
                assertThat(releaseOpen.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            opened.set(true);
            if (cancelled.get()) {
                throw new GatewayException(499, "STREAM_CANCELLED", "cancelled before body", null);
            }
            String body =
                    """
                    event: delta
                    data: {"content":"hi"}

                    event: done
                    data: {"incomplete":false}

                    """;
            return new GatewayStream(
                    new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
                    JsonMapper.builder().build());
        }

        @Override
        public void cancel() {
            cancelled.set(true);
            releaseOpen.countDown();
        }

        @Override
        public void close() {
            cancel();
        }
    }
}
