package com.modelpatchbay.business.session;

import com.modelpatchbay.business.application.ChatTurnService;
import com.modelpatchbay.business.application.TurnService;
import com.modelpatchbay.business.domain.session.TurnPersistResult;
import com.modelpatchbay.business.domain.session.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.modelpatchbay.business.application.FaqService;
import com.modelpatchbay.business.infrastructure.gateway.GatewayClient;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatResponse;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChoice;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChoiceMessage;
import com.modelpatchbay.business.application.HandoffService;
import com.modelpatchbay.business.application.IntentPolicy;
import com.modelpatchbay.business.api.session.SendMessageRequest;
import com.modelpatchbay.business.api.session.SendMessageResponse;
import com.modelpatchbay.business.infrastructure.session.mapper.MessageMapper;
import com.modelpatchbay.business.infrastructure.session.mapper.SessionMapper;
import com.modelpatchbay.business.application.TicketExtractor;
import com.modelpatchbay.business.application.TicketService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.mockito.ArgumentCaptor;

class SessionServiceTest {

    private final SessionMapper sessionMapper = mock(SessionMapper.class);
    private final MessageMapper messageMapper = mock(MessageMapper.class);
    private final TurnService turnService = mock(TurnService.class);
    private final TicketService ticketService = mock(TicketService.class);
    private final HandoffService handoffService = mock(HandoffService.class);
    private final FaqService faqService = new FaqService();
    private final GatewayClient gatewayClient = mock(GatewayClient.class);

    private ChatTurnService service;

    @AfterEach
    void closeFaq() throws Exception { faqService.close(); }

    @BeforeEach
    void setUp() {
        service = new ChatTurnService(
                turnService,
                ticketService,
                new IntentPolicy(),
                new TicketExtractor(),
                new com.modelpatchbay.business.application.GatewayChatService(messageMapper, faqService, gatewayClient)
        );

        TurnEntity turn = new TurnEntity();
        turn.setIdempotencyKey("shared-client-key");
        turn.setBusinessTraceId("trace-1");
        turn.setRequestHash("hash-1");
        turn.setClaimToken("token-1");
        TurnClaim claim = new TurnClaim();
        claim.setReplay(false);
        claim.setTurn(turn);
        when(turnService.claim(anyString(), anyInt(), anyString(), anyString(), anyString()))
                .thenReturn(claim);
        when(turnService.complete(any(), anyString(), anyString()))
                .thenReturn(result("ACTIVE"));
    }

    @Test
    void clarifyDoesNotCreateTicketOrCallGateway() {
        SendMessageResponse response = service.sendMessage("s1", request(1, "我要退款"));

        assertThat(response.getAction()).isEqualTo("CLARIFY");
        verify(gatewayClient, never()).chat(any());
        ArgumentCaptor<TurnPersistCommand> captor = ArgumentCaptor.forClass(TurnPersistCommand.class);
        verify(turnService).complete(captor.capture(), anyString(), anyString());
        assertThat(captor.getValue().isCreateTicket()).isFalse();
        assertThat(captor.getValue().isHandoff()).isFalse();
    }

    @Test
    void completeRefundCreatesDraftTicket() {
        SendMessageResponse response = service.sendMessage(
                "s1",
                request(1, "订单 FS20261212001 申请退款")
        );

        assertThat(response.getAction()).isEqualTo("DRAFT_TICKET");
        ArgumentCaptor<TurnPersistCommand> captor = ArgumentCaptor.forClass(TurnPersistCommand.class);
        verify(turnService).complete(captor.capture(), anyString(), anyString());
        assertThat(captor.getValue().isCreateTicket()).isTrue();
        assertThat(captor.getValue().getIssueType()).isEqualTo("refund");
        assertThat(captor.getValue().getTicketFields().getOrderId())
                .isEqualTo("FS20261212001");
    }

    @Test
    void handoffCreatesHandoffAndDoesNotCallGateway() {
        SendMessageResponse response = service.sendMessage("s1", request(1, "转人工"));

        assertThat(response.getAction()).isEqualTo("HANDOFF");
        verify(gatewayClient, never()).chat(any());
        ArgumentCaptor<TurnPersistCommand> captor = ArgumentCaptor.forClass(TurnPersistCommand.class);
        verify(turnService).complete(captor.capture(), anyString(), anyString());
        assertThat(captor.getValue().isHandoff()).isTrue();
    }

    @Test
    void scopesOutboundIdempotencyToTheBusinessSession() {
        when(gatewayClient.chat(any())).thenReturn(gatewayResponse("可在设置中关闭自动续费"));
        service.sendMessage("s1", request(1, "会员自动续费怎么关闭？"));
        service.sendMessage("s2", request(1, "会员自动续费怎么关闭？"));
        var sent = ArgumentCaptor.forClass(GatewayChatRequest.class);
        verify(gatewayClient, org.mockito.Mockito.times(2)).chat(sent.capture());
        assertThat(sent.getAllValues()).extracting(req -> req.getMetadata().get("idempotency_key"))
                .doesNotContainNull().doesNotHaveDuplicates();
    }

    @Test
    void answeredFaqCallsGateway() {
        when(gatewayClient.chat(any())).thenReturn(gatewayResponse("可在设置中关闭自动续费"));

        SendMessageResponse response = service.sendMessage(
                "s1",
                request(1, "会员自动续费怎么关闭？")
        );

        assertThat(response.getAction()).isEqualTo("ANSWER");
        assertThat(response.getReply()).isEqualTo("可在设置中关闭自动续费");
        verify(gatewayClient).chat(any());
    }

    @Test
    void replayReturnsStoredResponseWithoutGateway() {
        TurnEntity turn = new TurnEntity();
        turn.setBusinessTraceId("trace-1");
        turn.setRequestHash("hash-1");
        turn.setClaimToken("token-1");
        TurnClaim replay = new TurnClaim();
        replay.setReplay(true);
        replay.setTurn(turn);
        when(turnService.claim(anyString(), anyInt(), anyString(), anyString(), anyString()))
                .thenReturn(replay);

        SendMessageResponse stored = new SendMessageResponse();
        stored.setSessionId("s1");
        stored.setTurnId(1);
        stored.setAction("CLARIFY");
        stored.setReply("请提供订单号，我帮你处理。");
        when(turnService.replay(turn)).thenReturn(stored);

        SendMessageResponse response = service.sendMessage("s1", request(1, "我要退款"));

        assertThat(response.getAction()).isEqualTo("CLARIFY");
        assertThat(response.getReply()).isEqualTo("请提供订单号，我帮你处理。");
        verify(gatewayClient, never()).chat(any());
        verify(turnService, never()).complete(any(), anyString(), anyString());
    }

    private SendMessageRequest request(int turnId, String content) {
        SendMessageRequest request = new SendMessageRequest();
        request.setTurnId(turnId);
        request.setContent(content);
        return request;
    }

    private TurnPersistResult result(String status) {
        TurnPersistResult result = new TurnPersistResult();
        result.setSessionStatus(status);
        result.setHandoffState("none");
        result.setTicketCount(0);
        return result;
    }

    private GatewayChatResponse gatewayResponse(String content) {
        GatewayChoiceMessage message = new GatewayChoiceMessage();
        message.setRole("assistant");
        message.setContent(content);
        GatewayChoice choice = new GatewayChoice();
        choice.setMessage(message);
        GatewayChatResponse response = new GatewayChatResponse();
        response.setId("req_1");
        response.setChoices(List.of(choice));
        return response;
    }
}
