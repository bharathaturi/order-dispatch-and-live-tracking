package com.tomato.common;

import java.time.Instant;
import java.util.UUID;

public final class DomainEvents {
    private DomainEvents() {}

    public record OrderStatusChangedEvent(UUID orderId, String fromStatus, String toStatus, Instant timestamp) {}

    public record OrderAssignedEvent(UUID orderId, UUID riderId, Double riderLat, Double riderLng, Instant timestamp) {}

    public record RiderLocationUpdatedEvent(UUID riderId, double lat, double lng, Double heading, Double speedMps, Instant timestamp) {}

    public record DispatchRequestedEvent(UUID orderId) {}
}
