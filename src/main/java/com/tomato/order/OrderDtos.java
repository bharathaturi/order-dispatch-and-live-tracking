package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {
    private OrderDtos() {}

    public record LocationPoint(double lat, double lng) {}

    public record OrderItemInput(
            @NotBlank String name,
            @Min(1) @Max(1000) int quantity,
            @JsonProperty("unit_price") @JsonAlias({"unitPrice", "price"}) @DecimalMin("0.00") BigDecimal unitPrice
    ) {}

    public record CreateOrderRequest(
            @NotNull @JsonProperty("restaurant_id") @JsonAlias("restaurantId") UUID restaurantId,
            @JsonProperty("customer_id") @JsonAlias("customerId") UUID customerId,
            @Valid List<OrderItemInput> items,
            @JsonAlias({"amount"}) @DecimalMin("0.01") BigDecimal total,
            @JsonProperty("pickup_lat") @JsonAlias("pickupLat") Double pickupLat,
            @JsonProperty("pickup_lng") @JsonAlias("pickupLng") Double pickupLng,
            @JsonProperty("dropoff_lat") @JsonAlias("dropoffLat") Double dropoffLat,
            @JsonProperty("dropoff_lng") @JsonAlias("dropoffLng") Double dropoffLng,
            @JsonAlias({"delivery_location", "deliveryLocation"}) LocationPoint dropoff
    ) {}

    public record UpdateOrderStatusRequest(
            @NotNull OrderStatus status,
            String reason
    ) {}

    public record OrderItemResponse(
            UUID id,
            String name,
            int quantity,
            @JsonProperty("unit_price") BigDecimal unitPrice
    ) {}

    public record StatusHistoryResponse(
            @JsonProperty("from_status") String fromStatus,
            @JsonProperty("to_status") String toStatus,
            @JsonProperty("changed_by_role") String changedByRole,
            String reason,
            @JsonProperty("created_at") Instant createdAt
    ) {}

    public record RiderSummary(
            UUID id,
            boolean online,
            Double lat,
            Double lng,
            @JsonProperty("last_seen_at") Instant lastSeenAt
    ) {}

    public record OrderResponse(
            UUID id,
            OrderStatus status,
            BigDecimal total,
            @JsonProperty("payment_status") PaymentStatus paymentStatus,
            @JsonProperty("customer_id") UUID customerId,
            @JsonProperty("restaurant_id") UUID restaurantId,
            @JsonProperty("assigned_rider_id") UUID assignedRiderId,
            RiderSummary rider,
            LocationPoint pickup,
            LocationPoint dropoff,
            @JsonProperty("eta_seconds") Long etaSeconds,
            @JsonProperty("delay_reason") String delayReason,
            List<OrderItemResponse> items,
            @JsonProperty("status_history") List<StatusHistoryResponse> statusHistory,
            @JsonProperty("paid_at") Instant paidAt,
            @JsonProperty("accepted_at") Instant acceptedAt,
            @JsonProperty("ready_at") Instant readyAt,
            @JsonProperty("assigned_at") Instant assignedAt,
            @JsonProperty("picked_up_at") Instant pickedUpAt,
            @JsonProperty("delivered_at") Instant deliveredAt,
            @JsonProperty("cancelled_at") Instant cancelledAt,
            @JsonProperty("cancellation_reason") String cancellationReason,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt
    ) {}
}
