package com.tomato.actor;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "restaurants")
public class RestaurantEntity {
    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true)
    private UUID userId;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private double lat;

    @Column(nullable = false)
    private double lng;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public RestaurantEntity() {}

    public RestaurantEntity(UUID id, UUID userId, String name, double lat, double lng, Instant createdAt) {
        this.id = id;
        this.userId = userId;
        this.name = name;
        this.lat = lat;
        this.lng = lng;
        this.createdAt = createdAt;
    }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public String getName() { return name; }
    public double getLat() { return lat; }
    public double getLng() { return lng; }
    public Instant getCreatedAt() { return createdAt; }
}
