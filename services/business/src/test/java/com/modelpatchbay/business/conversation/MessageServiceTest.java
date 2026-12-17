package com.modelpatchbay.business.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.modelpatchbay.business.conversation.application.GatewayRequestFactory;
import com.modelpatchbay.business.conversation.application.MessageService;
import com.modelpatchbay.business.conversation.application.MessageServiceImpl;
import com.modelpatchbay.business.conversation.application.MessageWorkflow;
import com.modelpatchbay.business.conversation.application.TurnTransactionService;
import com.modelpatchbay.business.conversation.application.TurnTransactionService.CompleteTurnCommand;
import com.modelpatchbay.business.conversation.application.TurnTransactionService.TurnClaimResult;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.faq.FaqService;
import com.modelpatchbay.business.faq.FaqServiceImpl;
import com.modelpatchbay.business.gateway.GatewayClient;
import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.gateway.dto.GatewayChatResponse;
import com.modelpatchbay.business.gateway.dto.GatewayChatResponse.GatewayChoice;
import com.modelpatchbay.business.gateway.dto.GatewayChatResponse.GatewayChoiceMessage;
import com.modelpatchbay.business.intent.IntentPolicy;
import com.modelpatchbay.business.ticket.model.TicketExtractor;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

class MessageServiceTest {

    private final MessageMapper messageMapper = mock(MessageMapper.class);
    private final TurnTransactionService turnService = mock(TurnTransactionService.class);
    private static final FaqService faqService = new FaqServiceImpl();
    private final GatewayClient gatewayClient = mock(GatewayClient.class);

    private MessageService service;

    @AfterAll
    static void closeFaq() throws Exception {
        faqService.close();
    }

    @BeforeEach
    void setUp() {
        service =
                new MessageServiceImpl(
                        turnService,
                        new MessageWorkflow(
                                turnService, new IntentPolicy(), new TicketExtractor(), faqService),
                        new GatewayRequestFactory(messageMapper),
                        gatewayClient);

        TurnEntity turn = new TurnEntity();
        turn.setIdempotencyKey("shared-client-key");
        turn.setBusinessTraceId("trace-1");
        turn.setRequestHash("hash-1");
        turn.setClaimToken("token-1");
        TurnClaimResult claim = TurnClaimResult.claimed(turn);
        when(turnService.claim(anyString(), anyInt(), anyString(), anyString()))
                .thenAnswer(
                        invocation -> {
                            turn.setSessionId(invocation.getArgument(0));
                            turn.setTurnId(invocation.getArgument(1));
                            return claim;
                        });
        when(turnService.complete(any(), anyString(), anyString()))
                .thenAnswer(
                        invocation -> {
                            CompleteTurnCommand command = invocation.getArgument(0);
                            var response = new SendMessageResponse();
                            response.setAction(command.getAction().name());
                            response.setReply(command.getReply());
                            return response;
                        });
    }

    @Test
    void clarifyDoesNotCreateTicketOrCallGateway() {
        SendMessageResponse response = service.sendMessage("s1", request(1, "我要退款"));

        assertThat(response.getAction()).isEqualTo("CLARIFY");
        verify(gatewayClient, never()).chat(any());
        ArgumentCaptor<CompleteTurnCommand> captor =
                ArgumentCaptor.forClass(CompleteTurnCommand.class);
        verify(turnService).complete(captor.capture(), anyString(), anyString());
        assertThat(captor.getValue().isCreateTicket()).isFalse();
        assertThat(captor.getValue().isHandoff()).isFalse();
    }

    @Test
    void completeRefundCreatesDraftTicket() {
        SendMessageResponse response =
                service.sendMessage("s1", request(1, "订单 FS20261212001 申请退款"));

        assertThat(response.getAction()).isEqualTo("DRAFT_TICKET");
        ArgumentCaptor<CompleteTurnCommand> captor =
                ArgumentCaptor.forClass(CompleteTurnCommand.class);
        verify(turnService).complete(captor.capture(), anyString(), anyString());
        assertThat(captor.getValue().isCreateTicket()).isTrue();
        assertThat(captor.getValue().getIssueType()).isEqualTo("refund");
        assertThat(captor.getValue().getTicketFields().getOrderId()).isEqualTo("FS20261212001");
    }

    @Test
    void handoffCreatesHandoffAndDoesNotCallGateway() {
        SendMessageResponse response = service.sendMessage("s1", request(1, "转人工"));

        assertThat(response.getAction()).isEqualTo("HANDOFF");
        verify(gatewayClient, never()).chat(any());
        ArgumentCaptor<CompleteTurnCommand> captor =
                ArgumentCaptor.forClass(CompleteTurnCommand.class);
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
        assertThat(sent.getAllValues())
                .extracting(req -> req.getMetadata().get("idempotency_key"))
                .doesNotContainNull()
                .doesNotHaveDuplicates();
    }

    @Test
    void answeredFaqCallsGateway() {
        when(gatewayClient.chat(any())).thenReturn(gatewayResponse("可在设置中关闭自动续费"));

        SendMessageResponse response = service.sendMessage("s1", request(1, "会员自动续费怎么关闭？"));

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
        TurnClaimResult replay = TurnClaimResult.replay(turn);
        when(turnService.claim(anyString(), anyInt(), anyString(), anyString())).thenReturn(replay);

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
