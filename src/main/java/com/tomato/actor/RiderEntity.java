package com.tomato.actor;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "riders")
public class RiderEntity {
    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true)
    private UUID userId;

    @Column(nullable = false)
    private int capacity;

    @Column(name = "active_load", nullable = false)
    private int activeLoad;

    @Column(nullable = false)
    private boolean online;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    private Double heading;

    @Column(name = "speed_mps")
    private Double speedMps;

    @Column(name = "last_seen_at")
    private Instant lastSeenAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public RiderEntity() {}

    public RiderEntity(UUID id, UUID userId, int capacity, boolean online,
                       Double lastLat, Double lastLng, Instant lastSeenAt, Instant now) {
        this.id = id;
        this.userId = userId;
        this.capacity = capacity;
        this.activeLoad = 0;
        this.online = online;
        this.lastLat = lastLat;
        this.lastLng = lastLng;
        this.lastSeenAt = lastSeenAt;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public int getCapacity() { return capacity; }
    public int getActiveLoad() { return activeLoad; }
    public boolean isOnline() { return online; }
    public Double getLastLat() { return lastLat; }
    public Double getLastLng() { return lastLng; }
    public Double getHeading() { return heading; }
    public Double getSpeedMps() { return speedMps; }
    public Instant getLastSeenAt() { return lastSeenAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setActiveLoad(int activeLoad) { this.activeLoad = activeLoad; }
    public void setOnline(boolean online) { this.online = online; }
    public void setLastLat(Double lastLat) { this.lastLat = lastLat; }
    public void setLastLng(Double lastLng) { this.lastLng = lastLng; }
    public void setHeading(Double heading) { this.heading = heading; }
    public void setSpeedMps(Double speedMps) { this.speedMps = speedMps; }
    public void setLastSeenAt(Instant lastSeenAt) { this.lastSeenAt = lastSeenAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
