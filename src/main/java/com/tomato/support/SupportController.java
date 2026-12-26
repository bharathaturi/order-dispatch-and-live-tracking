package com.tomato.support;

import com.tomato.auth.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@Tag(name = "AI Support & Ops", description = "Tool-calling grounded AI support and delay-reason classification for operations")
public class SupportController {
    private final AiSupportService supportService;

    public SupportController(AiSupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/api/support/ask")
    @Operation(summary = "Ask grounded questions ('where is my order?', 'why is it late?') backed strictly by live DB tool calls")
    public SupportDtos.AskSupportResponse ask(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody SupportDtos.AskSupportRequest request
    ) {
        return supportService.ask(principal, request);
    }

    @GetMapping("/api/support/orders/{orderId}/history")
    @Operation(summary = "View persisted AI support Q&A audit logs for an order")
    public List<SupportLogEntity> history(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID orderId
    ) {
        return supportService.getOrderSupportHistory(principal, orderId);
    }

    @GetMapping("/api/ops/delays")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Ops dashboard summary of active delayed orders classified by delay reason (ADMIN only)")
    public SupportDtos.OpsDelaySummaryResponse opsDelays() {
        return supportService.getOpsDelays();
    }
}
