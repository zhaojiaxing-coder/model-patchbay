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
import com.modelpatchbay.business.conversation.application.GatewayChatService;
import com.modelpatchbay.business.conversation.application.StreamingSessionService;
import com.modelpatchbay.business.conversation.application.TurnClaim;
import com.modelpatchbay.business.conversation.application.TurnService;
import com.modelpatchbay.business.conversation.application.TurnWorkflow;
import com.modelpatchbay.business.conversation.contract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.faq.FaqService;
import com.modelpatchbay.business.gateway.GatewayClient;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.gateway.stream.GatewayStream;
import com.modelpatchbay.business.gateway.stream.GatewayStreamClient;
import com.modelpatchbay.business.gateway.stream.GatewayStreamHandle;
import com.modelpatchbay.business.intent.IntentPolicy;
import com.modelpatchbay.business.ticket.model.TicketExtractor;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

class StreamingSessionServiceTest {
    private final java.util.List<FaqService> faqServices = new java.util.ArrayList<>();

    private FaqService newFaq() {
        var faq = new FaqService();
        faqServices.add(faq);
        return faq;
    }

    @org.junit.jupiter.api.AfterEach
    void closeFaqs() throws Exception {
        for (var faq : faqServices) faq.close();
    }

    @Test
    void cancelAfterCompleteOwnsTerminalDoesNotFail() throws Exception {
        TurnService turnService = mock(TurnService.class);
        FaqService faqService = newFaq();
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(messageMapper.selectList(any())).thenReturn(List.of());

        TurnEntity turn = new TurnEntity();
        turn.setSessionId("s1");
        turn.setTurnId(1);
        turn.setIdempotencyKey("key-1");
        turn.setRequestHash("hash-1");
        turn.setClaimToken("token-1");
        turn.setBusinessTraceId("trace-1");
        TurnClaim claim = new TurnClaim();
        claim.setReplay(false);
        claim.setTurn(turn);
        when(turnService.claim(anyString(), anyInt(), anyString(), anyString()))
                .thenReturn(claim);

        CountDownLatch completeStarted = new CountDownLatch(1);
        CountDownLatch releaseComplete = new CountDownLatch(1);
        SendMessageResponse result = new SendMessageResponse();
        result.setSessionStatus("ACTIVE");
        result.setTicketCount(0);
        result.setHandoffState("none");
        when(turnService.complete(any(), anyString(), anyString())).thenAnswer(invocation -> {
            completeStarted.countDown();
            releaseComplete.await(2, TimeUnit.SECONDS);
            return result;
        });

        RecordingStreamClient client = new RecordingStreamClient();
        client.releaseOpen.countDown();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        StreamingSessionService service = new TestStreamingSessionService(
                turnService, faqService, messageMapper, client, executor, emitter
        );
        SendMessageRequest request = new SendMessageRequest();
        request.setTurnId(1);
        request.setContent("退款多久到账？");

        service.stream("s1", request);
        assertThat(completeStarted.await(1, TimeUnit.SECONDS)).isTrue();

        emitter.triggerCompletion();
        releaseComplete.countDown();

        verify(turnService, timeout(2000)).complete(any(), anyString(), anyString());
        verify(turnService, never()).fail(anyString(), anyInt(), anyString());
        executor.shutdownNow();
    }

    @Test
    void cancelBeforeUpstreamOpensDoesNotCompleteTurn() throws Exception {
        TurnService turnService = mock(TurnService.class);
        FaqService faqService = newFaq();
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(messageMapper.selectList(any())).thenReturn(List.of());

        TurnEntity turn = new TurnEntity();
        turn.setSessionId("s1");
        turn.setTurnId(1);
        turn.setIdempotencyKey("key-1");
        turn.setRequestHash("hash-1");
        turn.setClaimToken("token-1");
        turn.setBusinessTraceId("trace-1");
        TurnClaim claim = new TurnClaim();
        claim.setReplay(false);
        claim.setTurn(turn);
        when(turnService.claim(anyString(), anyInt(), anyString(), anyString()))
                .thenReturn(claim);

        RecordingStreamClient client = new RecordingStreamClient();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        StreamingSessionService service = new TestStreamingSessionService(
                turnService,
                faqService,
                messageMapper,
                client,
                executor,
                emitter
        );

        SendMessageRequest request = new SendMessageRequest();
        request.setTurnId(1);
        request.setContent("退款多久到账？");

        assertThat(service.stream("s1", request)).isSameAs(emitter);
        assertThat(client.openStarted.await(1, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(50);

        emitter.triggerCompletion();
        client.releaseOpen.countDown();

        verify(turnService, timeout(2000))
                .fail(eq("s1"), eq(1), eq("token-1"));
        Thread.sleep(200);
        verify(turnService, never()).complete(any(), anyString(), anyString());
        assertThat(client.opened.get()).isTrue();
        executor.shutdownNow();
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
            openStarted.countDown();
            return new RecordingHandle(releaseOpen, opened);
        }
    }

    private static final class RecordingHandle implements GatewayStreamHandle {

        private final CountDownLatch releaseOpen;
        private final AtomicBoolean opened;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        private RecordingHandle(CountDownLatch releaseOpen, AtomicBoolean opened) {
            this.releaseOpen = releaseOpen;
            this.opened = opened;
        }

        @Override
        public GatewayStream stream() {
            try {
                releaseOpen.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            opened.set(true);
            if (cancelled.get()) {
                throw new GatewayException(
                        499, "STREAM_CANCELLED", "cancelled before body", null
                );
            }
            String body = """
                    event: delta
                    data: {"content":"hi"}

                    event: done
                    data: {"incomplete":false}

                    """;
            return new GatewayStream(
                    new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
                    JsonMapper.builder().build()
            );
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

    private static final class TestStreamingSessionService extends StreamingSessionService {

        private final SseEmitter emitter;

        private TestStreamingSessionService(
                TurnService turnService,
                FaqService faqService,
                MessageMapper messageMapper,
                GatewayStreamClient streamClient,
                ExecutorService executor,
                SseEmitter emitter
        ) {
            super(
                    turnService,
                    new TurnWorkflow(turnService, new IntentPolicy(), new TicketExtractor(), faqService),
                    new GatewayChatService(messageMapper, mock(GatewayClient.class)),
                    streamClient,
                    executor
            );
            this.emitter = emitter;
        }

        @Override
        protected SseEmitter newEmitter() {
            return emitter;
        }
    }
}
