package com.tomato.location;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "rider_location_history")
public class RiderLocationHistoryEntity {
    @Id
    private UUID id;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Column(nullable = false)
    private double lat;

    @Column(nullable = false)
    private double lng;

    private Double heading;

    @Column(name = "speed_mps")
    private Double speedMps;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    public RiderLocationHistoryEntity() {}

    public RiderLocationHistoryEntity(UUID id, UUID riderId, double lat, double lng,
                                      Double heading, Double speedMps, Instant recordedAt) {
        this.id = id;
        this.riderId = riderId;
        this.lat = lat;
        this.lng = lng;
        this.heading = heading;
        this.speedMps = speedMps;
        this.recordedAt = recordedAt;
    }

    public UUID getId() { return id; }
    public UUID getRiderId() { return riderId; }
    public double getLat() { return lat; }
    public double getLng() { return lng; }
    public Instant getRecordedAt() { return recordedAt; }
}
