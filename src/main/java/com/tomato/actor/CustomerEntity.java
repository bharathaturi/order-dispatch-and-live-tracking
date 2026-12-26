package com.tomato.actor;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "customers")
public class CustomerEntity {
    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true)
    private UUID userId;

    @Column(name = "default_lat")
    private Double defaultLat;

    @Column(name = "default_lng")
    private Double defaultLng;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public CustomerEntity() {}

    public CustomerEntity(UUID id, UUID userId, Double defaultLat, Double defaultLng, Instant createdAt) {
        this.id = id;
        this.userId = userId;
        this.defaultLat = defaultLat;
        this.defaultLng = defaultLng;
        this.createdAt = createdAt;
    }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public Double getDefaultLat() { return defaultLat; }
    public Double getDefaultLng() { return defaultLng; }
    public Instant getCreatedAt() { return createdAt; }
}
