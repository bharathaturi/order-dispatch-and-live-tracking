package com.tomato.dispatch;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "dispatch_jobs")
public class DispatchJobEntity {
    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private DispatchJobStatus status;

    @Column(name = "current_round", nullable = false)
    private int currentRound;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "next_run_at", nullable = false)
    private Instant nextRunAt;

    @Column(name = "locked_at")
    private Instant lockedAt;

    @Column(name = "locked_by", length = 128)
    private String lockedBy;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public DispatchJobEntity() {}

    public DispatchJobEntity(UUID id, UUID orderId, Instant now) {
        this(id, orderId, 1, now);
    }

    public DispatchJobEntity(UUID id, UUID orderId, int currentRound, Instant now) {
        this.id = id;
        this.orderId = orderId;
        this.status = DispatchJobStatus.PENDING;
        this.currentRound = Math.max(1, currentRound);
        this.attemptCount = 0;
        this.nextRunAt = now;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public DispatchJobStatus getStatus() { return status; }
    public int getCurrentRound() { return currentRound; }
    public int getAttemptCount() { return attemptCount; }
    public Instant getNextRunAt() { return nextRunAt; }
    public Instant getLockedAt() { return lockedAt; }
    public String getLockedBy() { return lockedBy; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setStatus(DispatchJobStatus status) { this.status = status; }
    public void setCurrentRound(int currentRound) { this.currentRound = currentRound; }
    public void setAttemptCount(int attemptCount) { this.attemptCount = attemptCount; }
    public void setNextRunAt(Instant nextRunAt) { this.nextRunAt = nextRunAt; }
    public void setLockedAt(Instant lockedAt) { this.lockedAt = lockedAt; }
    public void setLockedBy(String lockedBy) { this.lockedBy = lockedBy; }
    public void setLastError(String lastError) { this.lastError = lastError; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
