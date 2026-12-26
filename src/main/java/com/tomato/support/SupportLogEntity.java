package com.tomato.support;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "support_logs")
public class SupportLogEntity {
    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "asked_by_user_id")
    private UUID askedByUserId;

    @Column(name = "asked_by_role", nullable = false, length = 32)
    private String askedByRole;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String answer;

    @Column(name = "status_snapshot", nullable = false, length = 32)
    private String statusSnapshot;

    @Column(name = "delay_reason", nullable = false, length = 64)
    private String delayReason;

    @Column(nullable = false, length = 64)
    private String mode;

    @Column(name = "tool_calls_json", nullable = false, columnDefinition = "TEXT")
    private String toolCallsJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public SupportLogEntity() {}

    public SupportLogEntity(UUID id, UUID orderId, UUID askedByUserId, String askedByRole,
                            String question, String answer, String statusSnapshot,
                            String delayReason, String mode, String toolCallsJson, Instant createdAt) {
        this.id = id;
        this.orderId = orderId;
        this.askedByUserId = askedByUserId;
        this.askedByRole = askedByRole;
        this.question = question;
        this.answer = answer;
        this.statusSnapshot = statusSnapshot;
        this.delayReason = delayReason;
        this.mode = mode;
        this.toolCallsJson = toolCallsJson;
        this.createdAt = createdAt;
    }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public UUID getAskedByUserId() { return askedByUserId; }
    public String getAskedByRole() { return askedByRole; }
    public String getQuestion() { return question; }
    public String getAnswer() { return answer; }
    public String getStatusSnapshot() { return statusSnapshot; }
    public String getDelayReason() { return delayReason; }
    public String getMode() { return mode; }
    public String getToolCallsJson() { return toolCallsJson; }
    public Instant getCreatedAt() { return createdAt; }
}
