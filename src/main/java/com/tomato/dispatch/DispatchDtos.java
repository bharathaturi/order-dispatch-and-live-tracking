package com.tomato.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.order.OrderDtos;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class DispatchDtos {
    private DispatchDtos() {}

    public record OfferItem(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            DispatchOfferStatus status,
            @JsonProperty("distance_meters") Double distanceMeters,
            @JsonProperty("expires_at") Instant expiresAt,
            OrderDtos.LocationPoint pickup,
            OrderDtos.LocationPoint dropoff
    ) {}

    public record OfferListResponse(List<OfferItem> offers) {}

    public record AcceptOfferResponse(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            DispatchOfferStatus status,
            @JsonProperty("rider_active_load") int riderActiveLoad,
            @JsonProperty("rider_capacity") int riderCapacity,
            @JsonProperty("eta_seconds") Long etaSeconds
    ) {}

    public record DeclineOfferResponse(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            DispatchOfferStatus status
    ) {}
}
