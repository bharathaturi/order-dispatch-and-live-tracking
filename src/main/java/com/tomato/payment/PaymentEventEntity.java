package com.tomato.payment;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_events")
public class PaymentEventEntity {
    @Id
    private UUID id;

    @Column(name = "external_event_id", nullable = false, unique = true)
    private String externalEventId;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "order_id")
    private UUID orderId;

    @Column(precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "raw_payload", nullable = false, columnDefinition = "TEXT")
    private String rawPayload;

    @Column(name = "signature_header", length = 512)
    private String signatureHeader;

    @Column(name = "processing_status", nullable = false, length = 32)
    private String processingStatus;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    public PaymentEventEntity() {}

    public PaymentEventEntity(UUID id, String externalEventId, String eventType, UUID orderId,
                              BigDecimal amount, String rawPayload, String signatureHeader,
                              String processingStatus, String errorMessage, Instant receivedAt) {
        this.id = id;
        this.externalEventId = externalEventId;
        this.eventType = eventType;
        this.orderId = orderId;
        this.amount = amount;
        this.rawPayload = rawPayload;
        this.signatureHeader = signatureHeader;
        this.processingStatus = processingStatus;
        this.errorMessage = errorMessage;
        this.receivedAt = receivedAt;
    }

    public UUID getId() { return id; }
    public String getExternalEventId() { return externalEventId; }
    public String getEventType() { return eventType; }
    public UUID getOrderId() { return orderId; }
    public BigDecimal getAmount() { return amount; }
    public String getProcessingStatus() { return processingStatus; }
    public String getErrorMessage() { return errorMessage; }
    public Instant getReceivedAt() { return receivedAt; }

    public void setProcessingStatus(String processingStatus) { this.processingStatus = processingStatus; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
}
