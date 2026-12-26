package com.tomato.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ApiException;
import com.tomato.common.DomainEvents;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderRepository;
import com.tomato.order.PaymentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentWebhookService {
    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);

    private final PaymentSignatureVerifier signatureVerifier;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate txTemplate;

    public PaymentWebhookService(PaymentSignatureVerifier signatureVerifier,
                                 PaymentEventRepository paymentEventRepository,
                                 OrderRepository orderRepository,
                                 ObjectMapper objectMapper,
                                 ApplicationEventPublisher eventPublisher,
                                 PlatformTransactionManager transactionManager) {
        this.signatureVerifier = signatureVerifier;
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    public Map<String, Object> processWebhook(String signatureHeader, byte[] rawBody) {
        // 1. Verify HMAC-SHA256 signature against exact raw bytes BEFORE parsing
        signatureVerifier.verify(signatureHeader, rawBody);

        // 2. Parse JSON payload
        String rawText = new String(rawBody, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception e) {
            throw ApiException.badRequest("MALFORMED_WEBHOOK_JSON", "Webhook body must be valid JSON");
        }

        String eventId = textOrNull(root, "id");
        if (eventId != null) {
            eventId = eventId.trim();
        }
        String eventType = textOrNull(root, "type");
        JsonNode data = root.path("data");
        String orderIdStr = textOrNull(data, "order_id");
        if (orderIdStr == null) {
            orderIdStr = textOrNull(data, "orderId");
        }
        if (eventId == null || eventId.isBlank()) {
            throw ApiException.badRequest("MISSING_EVENT_ID", "Webhook event 'id' is required");
        }
        if (eventType == null || eventType.isBlank()) {
            throw ApiException.badRequest("MISSING_EVENT_TYPE", "Webhook event 'type' is required");
        }

        UUID orderId = null;
        if (orderIdStr != null && !orderIdStr.isBlank()) {
            try {
                orderId = UUID.fromString(orderIdStr);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_ORDER_ID", "Webhook data.order_id must be a valid UUID");
            }
        }

        BigDecimal amount = null;
        if (data.has("amount") && !data.get("amount").isNull()) {
            try {
                amount = new BigDecimal(data.get("amount").asText());
                if (amount.compareTo(BigDecimal.ZERO) <= 0) {
                    throw ApiException.badRequest("INVALID_AMOUNT", "Webhook data.amount must be greater than 0");
                }
            } catch (NumberFormatException e) {
                throw ApiException.badRequest("INVALID_AMOUNT", "Webhook data.amount must be numeric");
            }
        }

        // 3. Process idempotently inside a transaction (catches concurrent duplicate event_id cleanly)
        final String finalEventId = eventId;
        final String finalEventType = eventType;
        final UUID finalOrderId = orderId;
        final BigDecimal finalAmount = amount;
        try {
            return txTemplate.execute(status -> applyEvent(finalEventId, finalEventType, finalOrderId, finalAmount, rawText, signatureHeader));
        } catch (DataIntegrityViolationException duplicateRace) {
            log.info("Duplicate payment webhook ignored concurrently: eventId={}", finalEventId);
            return Map.of(
                    "received", true,
                    "duplicate", true,
                    "event_id", finalEventId
            );
        }
    }

    private Map<String, Object> applyEvent(String eventId, String eventType, UUID orderId,
                                           BigDecimal amount, String rawText, String signatureHeader) {
        if (paymentEventRepository.existsByExternalEventId(eventId)) {
            return Map.of(
                    "received", true,
                    "duplicate", true,
                    "event_id", eventId
            );
        }

        Instant now = Instant.now();
        PaymentEventEntity event = new PaymentEventEntity(
                UUID.randomUUID(), eventId, eventType, orderId, amount,
                rawText, signatureHeader, "RECEIVED", null, now
        );
        paymentEventRepository.saveAndFlush(event);

        if ("payment.succeeded".equals(eventType)) {
            if (orderId == null) {
                event.setProcessingStatus("FAILED");
                event.setErrorMessage("Missing data.order_id");
                paymentEventRepository.save(event);
                throw ApiException.badRequest("MISSING_ORDER_ID", "data.order_id is required for payment.succeeded");
            }
            OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                    .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

            if (order.getStatus() == com.tomato.order.OrderStatus.CANCELLED) {
                throw ApiException.conflict("ORDER_CANCELLED", "Cannot apply payment.succeeded to a cancelled order");
            }

            if (amount != null && order.getTotal().compareTo(amount) != 0) {
                event.setProcessingStatus("FAILED");
                event.setErrorMessage("Amount mismatch: expected " + order.getTotal() + ", got " + amount);
                paymentEventRepository.save(event);
                throw ApiException.unprocessable("PAYMENT_AMOUNT_MISMATCH",
                        "Payment amount " + amount + " does not match order total " + order.getTotal());
            }

            if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                order.setPaymentStatus(PaymentStatus.SUCCEEDED);
                order.setPaidAt(now);
                order.setPaymentEventId(eventId);
                if ("PAYMENT_PENDING".equals(order.getDelayReason())) {
                    order.setDelayReason(null);
                }
                order.setUpdatedAt(now);
                orderRepository.save(order);
                eventPublisher.publishEvent(new DomainEvents.OrderStatusChangedEvent(
                        order.getId(), order.getStatus().name(), order.getStatus().name(), now));
            }
            event.setProcessingStatus("PROCESSED");
            paymentEventRepository.save(event);
            return Map.of(
                    "received", true,
                    "duplicate", false,
                    "event_id", eventId,
                    "order_id", order.getId().toString(),
                    "payment_status", order.getPaymentStatus().name()
            );
        }

        if ("payment.failed".equals(eventType) && orderId != null) {
            orderRepository.findByIdForUpdate(orderId).ifPresent(order -> {
                if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                    order.setPaymentStatus(PaymentStatus.FAILED);
                    order.setUpdatedAt(now);
                    orderRepository.save(order);
                }
            });
            event.setProcessingStatus("PROCESSED");
            paymentEventRepository.save(event);
            return Map.of(
                    "received", true,
                    "duplicate", false,
                    "event_id", eventId,
                    "order_id", orderId.toString(),
                    "payment_status", PaymentStatus.FAILED.name()
            );
        }

        event.setProcessingStatus("IGNORED");
        paymentEventRepository.save(event);
        return Map.of(
                "received", true,
                "duplicate", false,
                "event_id", eventId,
                "type", eventType
        );
    }

    private String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asText();
    }
}
