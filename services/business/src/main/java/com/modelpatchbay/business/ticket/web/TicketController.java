package com.modelpatchbay.business.ticket.web;

import com.modelpatchbay.business.shared.web.ApiResponse;
import com.modelpatchbay.business.ticket.application.TicketService;
import com.modelpatchbay.business.ticket.contract.TicketContract.TicketDecisionRequest;
import com.modelpatchbay.business.ticket.contract.TicketContract.TicketView;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/tickets")
public class TicketController {

    private final TicketService ticketService;

    public TicketController(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    @GetMapping("/{ticketId}")
    public ApiResponse<TicketView> get(@PathVariable String ticketId) {
        return ApiResponse.ok(ticketService.toView(ticketService.get(ticketId)));
    }

    @PostMapping("/{ticketId}/confirm")
    public ApiResponse<TicketView> confirm(
            @PathVariable String ticketId,
            @RequestBody(required = false) TicketDecisionRequest request) {
        return ApiResponse.ok(ticketService.toView(ticketService.confirm(ticketId, request)));
    }

    @PostMapping("/{ticketId}/cancel")
    public ApiResponse<TicketView> cancel(
            @PathVariable String ticketId,
            @RequestBody(required = false) TicketDecisionRequest request) {
        return ApiResponse.ok(ticketService.toView(ticketService.cancel(ticketId, request)));
    }
}
