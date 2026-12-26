package com.tomato.tracking;

import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.auth.UserPrincipal;
import com.tomato.common.ApiException;
import com.tomato.common.DomainEvents;
import com.tomato.order.EtaCalculator;
import com.tomato.order.OrderDtos;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class TrackingService {
    private static final List<OrderStatus> ACTIVE_TRACKING_STATUSES = List.of(OrderStatus.READY, OrderStatus.PICKED_UP);

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final OrderService orderService;
    private final EtaCalculator etaCalculator;
    private final TrackingBroadcaster broadcaster;

    public TrackingService(OrderRepository orderRepository,
                           RiderRepository riderRepository,
                           OrderService orderService,
                           EtaCalculator etaCalculator,
                           TrackingBroadcaster broadcaster) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.orderService = orderService;
        this.etaCalculator = etaCalculator;
        this.broadcaster = broadcaster;
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribe(UserPrincipal principal, UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        orderService.assertCanViewOrder(principal, order);
        RiderEntity rider = order.getAssignedRiderId() != null
                ? riderRepository.findById(order.getAssignedRiderId()).orElse(null) : null;
        TrackingEventPayload snapshot = buildPayload("snapshot", order, rider, Instant.now());
        SseEmitter emitter = broadcaster.register(orderId, snapshot);
        if (order.getStatus().isTerminal()) {
            emitter.complete();
        }
        return emitter;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(DomainEvents.OrderStatusChangedEvent event) {
        orderRepository.findById(event.orderId()).ifPresent(order -> {
            RiderEntity rider = order.getAssignedRiderId() != null
                    ? riderRepository.findById(order.getAssignedRiderId()).orElse(null) : null;
            TrackingEventPayload payload = buildPayload("status", order, rider, event.timestamp());
            broadcaster.publish(order.getId(), payload, order.getStatus().isTerminal());
        });
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderAssigned(DomainEvents.OrderAssignedEvent event) {
        orderRepository.findById(event.orderId()).ifPresent(order -> {
            RiderEntity rider = riderRepository.findById(event.riderId()).orElse(null);
            TrackingEventPayload payload = buildPayload("assignment", order, rider, event.timestamp());
            broadcaster.publish(order.getId(), payload, false);
        });
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRiderLocationUpdated(DomainEvents.RiderLocationUpdatedEvent event) {
        List<OrderEntity> activeOrders = orderRepository.findByAssignedRiderIdAndStatusIn(
                event.riderId(), ACTIVE_TRACKING_STATUSES);
        if (activeOrders.isEmpty()) {
            return;
        }
        RiderEntity rider = riderRepository.findById(event.riderId()).orElse(null);
        for (OrderEntity order : activeOrders) {
            TrackingEventPayload payload = buildPayload("location", order, rider, event.timestamp());
            broadcaster.publish(order.getId(), payload, false);
        }
    }

    private TrackingEventPayload buildPayload(String eventType, OrderEntity order, RiderEntity rider, Instant ts) {
        Long eta = etaCalculator.estimateEtaSeconds(order, rider);
        Double dist = etaCalculator.distanceToTargetMeters(order, rider);
        return new TrackingEventPayload(
                eventType,
                order.getId(),
                order.getStatus().name(),
                order.getPaymentStatus().name(),
                order.getAssignedRiderId(),
                rider != null ? rider.getLastLat() : null,
                rider != null ? rider.getLastLng() : null,
                rider != null ? rider.isOnline() : null,
                dist != null ? Math.round(dist * 10.0) / 10.0 : null,
                eta,
                new OrderDtos.LocationPoint(order.getPickupLat(), order.getPickupLng()),
                new OrderDtos.LocationPoint(order.getDropoffLat(), order.getDropoffLng()),
                ts
        );
    }
}
