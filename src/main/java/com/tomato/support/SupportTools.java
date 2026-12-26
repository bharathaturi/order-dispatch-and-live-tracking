package com.tomato.support;

import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.dispatch.DispatchOfferEntity;
import com.tomato.dispatch.DispatchOfferRepository;
import com.tomato.dispatch.DispatchOfferStatus;
import com.tomato.order.EtaCalculator;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatusHistoryEntity;
import com.tomato.order.OrderStatusHistoryRepository;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read-only, grounded tools backed directly by live database state.
 * Used identically by both LLM function/tool calling and deterministic tool calling.
 */
@Component
public class SupportTools {
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final EtaCalculator etaCalculator;
    private final DelayClassifier delayClassifier;

    public SupportTools(OrderRepository orderRepository,
                        RiderRepository riderRepository,
                        DispatchOfferRepository offerRepository,
                        OrderStatusHistoryRepository historyRepository,
                        EtaCalculator etaCalculator,
                        DelayClassifier delayClassifier) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.historyRepository = historyRepository;
        this.etaCalculator = etaCalculator;
        this.delayClassifier = delayClassifier;
    }

    public Map<String, Object> executeTool(String toolName, UUID orderId) {
        return switch (toolName) {
            case "get_order_status" -> getOrderStatus(orderId);
            case "get_delivery_tracking" -> getDeliveryTracking(orderId);
            case "get_dispatch_history" -> getDispatchHistory(orderId);
            case "get_order_timeline" -> getOrderTimeline(orderId);
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
    }

    public Map<String, Object> getOrderStatus(UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId.toString());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", order.getId().toString());
        out.put("status", order.getStatus().name());
        out.put("payment_status", order.getPaymentStatus().name());
        out.put("total", order.getTotal());
        out.put("restaurant_id", order.getRestaurantId().toString());
        out.put("assigned_rider_id", order.getAssignedRiderId() != null ? order.getAssignedRiderId().toString() : null);
        out.put("created_at", order.getCreatedAt().toString());
        out.put("updated_at", order.getUpdatedAt().toString());
        if (order.getCancellationReason() != null) {
            out.put("cancellation_reason", order.getCancellationReason());
        }
        return out;
    }

    public Map<String, Object> getDeliveryTracking(UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId.toString());
        }
        RiderEntity rider = order.getAssignedRiderId() != null
                ? riderRepository.findById(order.getAssignedRiderId()).orElse(null) : null;
        Long eta = etaCalculator.estimateEtaSeconds(order, rider);
        Double distMeters = etaCalculator.distanceToTargetMeters(order, rider);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", order.getId().toString());
        out.put("status", order.getStatus().name());
        out.put("eta_seconds", eta);
        out.put("distance_meters", distMeters != null ? Math.round(distMeters * 10.0) / 10.0 : null);
        out.put("rider_assigned", rider != null);
        if (rider != null) {
            long silentSec = rider.getLastSeenAt() != null
                    ? Duration.between(rider.getLastSeenAt(), Instant.now()).toSeconds() : -1;
            out.put("rider_id", rider.getId().toString());
            out.put("rider_online", rider.isOnline());
            out.put("rider_lat", rider.getLastLat());
            out.put("rider_lng", rider.getLastLng());
            out.put("rider_last_seen_seconds_ago", silentSec);
        }
        return out;
    }

    public Map<String, Object> getDispatchHistory(UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId.toString());
        }
        RiderEntity rider = order.getAssignedRiderId() != null
                ? riderRepository.findById(order.getAssignedRiderId()).orElse(null) : null;
        List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByOfferedAtAsc(orderId);
        DelayClassifier.DelayClassification classification =
                delayClassifier.classify(order, rider, offers, Instant.now());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", orderId.toString());
        out.put("total_offers", offers.size());
        out.put("pending_offers", offers.stream().filter(o -> o.getStatus() == DispatchOfferStatus.PENDING).count());
        out.put("expired_offers", offers.stream().filter(o -> o.getStatus() == DispatchOfferStatus.EXPIRED).count());
        out.put("declined_offers", offers.stream().filter(o -> o.getStatus() == DispatchOfferStatus.DECLINED).count());
        out.put("accepted_offers", offers.stream().filter(o -> o.getStatus() == DispatchOfferStatus.ACCEPTED).count());
        out.put("delay_reason", classification.reason().name());
        out.put("delay_severity", classification.severity());
        out.put("delay_explanation", classification.explanation());
        out.put("evidence", classification.evidence());
        return out;
    }

    public Map<String, Object> getOrderTimeline(UUID orderId) {
        List<OrderStatusHistoryEntity> history = historyRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        List<Map<String, Object>> events = new ArrayList<>();
        for (OrderStatusHistoryEntity h : history) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("from", h.getFromStatus());
            item.put("to", h.getToStatus());
            item.put("role", h.getChangedByRole());
            item.put("reason", h.getReason());
            item.put("at", h.getCreatedAt().toString());
            events.add(item);
        }
        return Map.of("order_id", orderId.toString(), "events", events);
    }
}
