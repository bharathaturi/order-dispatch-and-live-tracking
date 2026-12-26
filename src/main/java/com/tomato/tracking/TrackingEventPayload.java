package com.tomato.tracking;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.order.OrderDtos;

import java.time.Instant;
import java.util.UUID;

public record TrackingEventPayload(
        @JsonProperty("event_type") String eventType,
        @JsonProperty("order_id") UUID orderId,
        String status,
        @JsonProperty("payment_status") String paymentStatus,
        @JsonProperty("assigned_rider_id") UUID assignedRiderId,
        @JsonProperty("rider_lat") Double riderLat,
        @JsonProperty("rider_lng") Double riderLng,
        @JsonProperty("rider_online") Boolean riderOnline,
        @JsonProperty("distance_meters") Double distanceMeters,
        @JsonProperty("eta_seconds") Long etaSeconds,
        OrderDtos.LocationPoint pickup,
        OrderDtos.LocationPoint dropoff,
        Instant timestamp
) {}
