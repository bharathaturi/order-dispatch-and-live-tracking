package com.tomato.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class SupportDtos {
    private SupportDtos() {}

    public record AskSupportRequest(
            @NotNull @JsonProperty("order_id") @JsonAlias("orderId") UUID orderId,
            @NotBlank String question
    ) {}

    public record ToolCallTrace(
            String tool,
            Map<String, Object> arguments,
            Map<String, Object> result
    ) {}

    public record AskSupportResponse(
            String answer,
            @JsonProperty("order_id") UUID orderId,
            String status,
            @JsonProperty("payment_status") String paymentStatus,
            @JsonProperty("eta_seconds") Long etaSeconds,
            @JsonProperty("delay_reason") DelayReason delayReason,
            @JsonProperty("delay_severity") String delaySeverity,
            @JsonProperty("delay_explanation") String delayExplanation,
            String mode,
            @JsonProperty("tool_calls") List<ToolCallTrace> toolCalls
    ) {}

    public record DelayedOrderEntry(
            @JsonProperty("order_id") UUID orderId,
            String status,
            @JsonProperty("delay_reason") DelayReason delayReason,
            String severity,
            String explanation,
            List<String> evidence
    ) {}

    public record OpsDelaySummaryResponse(
            @JsonProperty("total_active_orders") int totalActiveOrders,
            @JsonProperty("total_delayed_orders") int totalDelayedOrders,
            @JsonProperty("counts_by_reason") Map<String, Long> countsByReason,
            List<DelayedOrderEntry> orders
    ) {}
}
