package com.tomato.order;

import com.tomato.actor.CustomerRepository;
import com.tomato.actor.RestaurantEntity;
import com.tomato.actor.RestaurantRepository;
import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.auth.Role;
import com.tomato.auth.UserPrincipal;
import com.tomato.common.ApiException;
import com.tomato.common.DomainEvents;
import com.tomato.common.GeoUtils;
import com.tomato.dispatch.DispatchJobEntity;
import com.tomato.dispatch.DispatchJobRepository;
import com.tomato.dispatch.DispatchJobStatus;
import com.tomato.dispatch.DispatchOfferRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderService {
    private static final List<DispatchJobStatus> ACTIVE_JOB_STATUSES =
            List.of(DispatchJobStatus.PENDING, DispatchJobStatus.PROCESSING);

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final RestaurantRepository restaurantRepository;
    private final CustomerRepository customerRepository;
    private final RiderRepository riderRepository;
    private final DispatchJobRepository dispatchJobRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final EtaCalculator etaCalculator;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate txTemplate;

    public OrderService(OrderRepository orderRepository,
                        OrderItemRepository orderItemRepository,
                        OrderStatusHistoryRepository historyRepository,
                        RestaurantRepository restaurantRepository,
                        CustomerRepository customerRepository,
                        RiderRepository riderRepository,
                        DispatchJobRepository dispatchJobRepository,
                        DispatchOfferRepository dispatchOfferRepository,
                        EtaCalculator etaCalculator,
                        ApplicationEventPublisher eventPublisher,
                        PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.historyRepository = historyRepository;
        this.restaurantRepository = restaurantRepository;
        this.customerRepository = customerRepository;
        this.riderRepository = riderRepository;
        this.dispatchJobRepository = dispatchJobRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.etaCalculator = etaCalculator;
        this.eventPublisher = eventPublisher;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    public record CreateOrderResult(OrderDtos.OrderResponse order, boolean replayed) {}

    public CreateOrderResult createOrder(UserPrincipal principal, String idempotencyKey, OrderDtos.CreateOrderRequest req) {
        if (principal.role() != Role.CUSTOMER && principal.role() != Role.ADMIN) {
            throw ApiException.forbidden("ROLE_FORBIDDEN", "Only customers or admins can place orders");
        }
        String trimmedKey = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (trimmedKey.isEmpty() || trimmedKey.length() > 255) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key header is required (1-255 chars)");
        }

        UUID customerId = resolveCustomerId(principal, req.customerId());
        RestaurantEntity restaurant = restaurantRepository.findById(req.restaurantId())
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found: " + req.restaurantId()));

        double pickupLat = req.pickupLat() != null ? req.pickupLat() : restaurant.getLat();
        double pickupLng = req.pickupLng() != null ? req.pickupLng() : restaurant.getLng();
        double dropoffLat;
        double dropoffLng;
        if (req.dropoffLat() != null && req.dropoffLng() != null) {
            dropoffLat = req.dropoffLat();
            dropoffLng = req.dropoffLng();
        } else if (req.dropoff() != null) {
            dropoffLat = req.dropoff().lat();
            dropoffLng = req.dropoff().lng();
        } else {
            dropoffLat = restaurant.getLat() + 0.012;
            dropoffLng = restaurant.getLng() + 0.012;
        }
        GeoUtils.validateCoordinates(pickupLat, pickupLng);
        GeoUtils.validateCoordinates(dropoffLat, dropoffLng);

        BigDecimal total = computeTotal(req);
        if (total.compareTo(BigDecimal.ZERO) <= 0) {
            throw ApiException.badRequest("INVALID_TOTAL", "Order total must be greater than 0");
        }

        String requestHash = hashRequest(customerId, req.restaurantId(), total, pickupLat, pickupLng, dropoffLat, dropoffLng, req.items());

        try {
            return txTemplate.execute(status -> {
                Optional<OrderEntity> existingOpt = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, trimmedKey);
                if (existingOpt.isPresent()) {
                    return handleExistingIdempotent(existingOpt.get(), requestHash);
                }
                Instant now = Instant.now();
                OrderEntity order = new OrderEntity();
                order.setId(UUID.randomUUID());
                order.setCustomerId(customerId);
                order.setRestaurantId(restaurant.getId());
                order.setStatus(OrderStatus.PLACED);
                order.setPaymentStatus(PaymentStatus.PENDING);
                order.setTotal(total);
                order.setPickupLat(pickupLat);
                order.setPickupLng(pickupLng);
                order.setDropoffLat(dropoffLat);
                order.setDropoffLng(dropoffLng);
                order.setIdempotencyKey(trimmedKey);
                order.setRequestHash(requestHash);
                order.setCreatedAt(now);
                order.setUpdatedAt(now);

                orderRepository.saveAndFlush(order);

                List<OrderItemEntity> savedItems = new ArrayList<>();
                if (req.items() != null && !req.items().isEmpty()) {
                    for (OrderDtos.OrderItemInput item : req.items()) {
                        BigDecimal unitPrice = item.unitPrice() != null
                                ? item.unitPrice().setScale(2, RoundingMode.HALF_UP)
                                : total.divide(BigDecimal.valueOf(req.items().stream().mapToInt(OrderDtos.OrderItemInput::quantity).sum()), 2, RoundingMode.HALF_UP);
                        savedItems.add(orderItemRepository.save(new OrderItemEntity(
                                UUID.randomUUID(), order.getId(), item.name().trim(), item.quantity(), unitPrice)));
                    }
                }

                OrderStatusHistoryEntity history = historyRepository.save(new OrderStatusHistoryEntity(
                        UUID.randomUUID(), order.getId(), null, OrderStatus.PLACED.name(),
                        principal.userId(), principal.role().name(), "Order placed", now));

                eventPublisher.publishEvent(new DomainEvents.OrderStatusChangedEvent(
                        order.getId(), null, OrderStatus.PLACED.name(), now));

                return new CreateOrderResult(toResponse(order, null, savedItems, List.of(history)), false);
            });
        } catch (DataIntegrityViolationException raceEx) {
            return txTemplate.execute(status -> {
                OrderEntity concurrent = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, trimmedKey)
                        .orElseThrow(() -> raceEx);
                return handleExistingIdempotent(concurrent, requestHash);
            });
        }
    }

    private CreateOrderResult handleExistingIdempotent(OrderEntity existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw ApiException.conflict(
                    "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different order payload"
            );
        }
        RiderEntity rider = existing.getAssignedRiderId() != null
                ? riderRepository.findById(existing.getAssignedRiderId()).orElse(null) : null;
        return new CreateOrderResult(buildResponse(existing, rider), true);
    }

    @Transactional(readOnly = true)
    public OrderDtos.OrderResponse getOrder(UserPrincipal principal, UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        assertCanViewOrder(principal, order);
        RiderEntity rider = order.getAssignedRiderId() != null
                ? riderRepository.findById(order.getAssignedRiderId()).orElse(null) : null;
        return buildResponse(order, rider);
    }

    @Transactional(readOnly = true)
    public List<OrderDtos.OrderResponse> listOrders(UserPrincipal principal) {
        List<OrderEntity> orders = switch (principal.role()) {
            case ADMIN -> orderRepository.findAll();
            case CUSTOMER -> orderRepository.findByCustomerIdOrderByCreatedAtDesc(principal.actorId());
            case RESTAURANT -> orderRepository.findByRestaurantIdOrderByCreatedAtDesc(principal.actorId());
            case RIDER -> orderRepository.findByAssignedRiderIdOrderByCreatedAtDesc(principal.actorId());
        };
        return orders.stream()
                .map(o -> buildResponse(o, o.getAssignedRiderId() != null
                        ? riderRepository.findById(o.getAssignedRiderId()).orElse(null) : null))
                .toList();
    }

    @Transactional
    public OrderDtos.OrderResponse updateStatus(UserPrincipal principal, UUID orderId, OrderDtos.UpdateOrderStatusRequest req) {
        // Canonical lock ordering: orders -> riders -> dispatch_offers
        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        assertCanActOnOrderForStatus(principal, order, req.status());

        OrderStatus current = order.getStatus();
        OrderStatus target = req.status();
        current.validateTransition(target, principal.role());

        // Gate acceptance strictly on succeeded payment webhook
        if (target == OrderStatus.ACCEPTED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            throw ApiException.conflict(
                    "PAYMENT_REQUIRED",
                    "Order cannot be accepted before payment succeeds (current payment_status: " + order.getPaymentStatus() + ")"
            );
        }

        // Rider must be assigned before picking up / delivering
        if ((target == OrderStatus.PICKED_UP || target == OrderStatus.DELIVERED) && order.getAssignedRiderId() == null) {
            throw ApiException.conflict("NO_RIDER_ASSIGNED", "Cannot mark order " + target + " without an assigned rider");
        }

        Instant now = Instant.now();
        order.setStatus(target);
        order.setUpdatedAt(now);

        RiderEntity rider = null;
        switch (target) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> {
                order.setReadyAt(now);
                // Atomically enqueue dispatch job inside the SAME DB transaction (never dispatches inline inside HTTP!)
                if (!dispatchJobRepository.existsByOrderIdAndStatusIn(order.getId(), ACTIVE_JOB_STATUSES)) {
                    dispatchJobRepository.save(new DispatchJobEntity(UUID.randomUUID(), order.getId(), now));
                }
                eventPublisher.publishEvent(new DomainEvents.DispatchRequestedEvent(order.getId()));
            }
            case PICKED_UP -> {
                order.setPickedUpAt(now);
                if (order.getAssignedRiderId() != null) {
                    rider = riderRepository.findById(order.getAssignedRiderId()).orElse(null);
                }
            }
            case DELIVERED -> {
                order.setDeliveredAt(now);
                order.setDelayReason(null);
                rider = releaseRiderLoad(order);
                dispatchJobRepository.completeActiveJobsForOrder(order.getId(), ACTIVE_JOB_STATUSES, DispatchJobStatus.DONE, now);
                dispatchOfferRepository.cancelPendingOffersForOrder(order.getId(), now);
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setCancellationReason(req.reason());
                order.setDelayReason("ORDER_CANCELLED");
                rider = releaseRiderLoad(order);
                dispatchJobRepository.cancelActiveJobsForOrder(order.getId(), ACTIVE_JOB_STATUSES, DispatchJobStatus.CANCELLED, now);
                dispatchOfferRepository.cancelPendingOffersForOrder(order.getId(), now);
            }
            case PLACED -> {}
        }

        if (rider == null && order.getAssignedRiderId() != null) {
            rider = riderRepository.findById(order.getAssignedRiderId()).orElse(null);
        }

        orderRepository.save(order);
        historyRepository.save(new OrderStatusHistoryEntity(
                UUID.randomUUID(), order.getId(), current.name(), target.name(),
                principal.userId(), principal.role().name(), req.reason(), now));

        eventPublisher.publishEvent(new DomainEvents.OrderStatusChangedEvent(
                order.getId(), current.name(), target.name(), now));

        return buildResponse(order, rider);
    }

    private RiderEntity releaseRiderLoad(OrderEntity order) {
        if (order.getAssignedRiderId() == null) {
            return null;
        }
        RiderEntity rider = riderRepository.findByIdForUpdate(order.getAssignedRiderId()).orElse(null);
        if (rider != null && rider.getActiveLoad() > 0) {
            rider.setActiveLoad(rider.getActiveLoad() - 1);
            rider.setUpdatedAt(Instant.now());
            riderRepository.save(rider);
        }
        return rider;
    }

    public void assertCanViewOrder(UserPrincipal principal, OrderEntity order) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        boolean allowed = switch (principal.role()) {
            case CUSTOMER -> order.getCustomerId().equals(principal.actorId());
            case RESTAURANT -> order.getRestaurantId().equals(principal.actorId());
            case RIDER -> order.getAssignedRiderId() != null && order.getAssignedRiderId().equals(principal.actorId());
            case ADMIN -> true;
        };
        if (!allowed) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to access this order");
        }
    }

    private void assertCanActOnOrderForStatus(UserPrincipal principal, OrderEntity order, OrderStatus target) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        switch (principal.role()) {
            case CUSTOMER -> {
                if (!order.getCustomerId().equals(principal.actorId())) {
                    throw ApiException.forbidden("FORBIDDEN", "You do not own this order");
                }
            }
            case RESTAURANT -> {
                if (!order.getRestaurantId().equals(principal.actorId())) {
                    throw ApiException.forbidden("FORBIDDEN", "This order belongs to another restaurant");
                }
            }
            case RIDER -> {
                if (order.getAssignedRiderId() == null || !order.getAssignedRiderId().equals(principal.actorId())) {
                    throw ApiException.forbidden("FORBIDDEN", "You are not the assigned rider for this order");
                }
            }
            case ADMIN -> {}
        }
    }

    private UUID resolveCustomerId(UserPrincipal principal, UUID requestedCustomerId) {
        if (principal.role() == Role.CUSTOMER) {
            if (requestedCustomerId != null && !requestedCustomerId.equals(principal.actorId())) {
                throw ApiException.forbidden("FORBIDDEN", "Cannot create an order for another customer");
            }
            if (principal.actorId() == null || !customerRepository.existsById(principal.actorId())) {
                throw ApiException.badRequest("CUSTOMER_NOT_FOUND", "Customer profile not found for token");
            }
            return principal.actorId();
        }
        if (requestedCustomerId == null) {
            throw ApiException.badRequest("CUSTOMER_REQUIRED", "customer_id is required when ordering as ADMIN");
        }
        if (!customerRepository.existsById(requestedCustomerId)) {
            throw ApiException.notFound("CUSTOMER_NOT_FOUND", "Customer not found: " + requestedCustomerId);
        }
        return requestedCustomerId;
    }

    private BigDecimal computeTotal(OrderDtos.CreateOrderRequest req) {
        if (req.items() != null && !req.items().isEmpty()) {
            boolean allPriced = req.items().stream().allMatch(i -> i.unitPrice() != null);
            if (allPriced) {
                BigDecimal sum = BigDecimal.ZERO;
                for (OrderDtos.OrderItemInput item : req.items()) {
                    sum = sum.add(item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())));
                }
                if (req.total() != null && req.total().compareTo(sum) != 0) {
                    return req.total().setScale(2, RoundingMode.HALF_UP);
                }
                return sum.setScale(2, RoundingMode.HALF_UP);
            }
        }
        if (req.total() != null) {
            return req.total().setScale(2, RoundingMode.HALF_UP);
        }
        throw ApiException.badRequest("TOTAL_REQUIRED", "Provide either priced items or an explicit total > 0");
    }

    private String hashRequest(UUID customerId, UUID restaurantId, BigDecimal total,
                               double pLat, double pLng, double dLat, double dLng,
                               List<OrderDtos.OrderItemInput> items) {
        StringBuilder sb = new StringBuilder();
        sb.append(customerId).append('|').append(restaurantId).append('|')
                .append(total.stripTrailingZeros().toPlainString()).append('|')
                .append(pLat).append('|').append(pLng).append('|')
                .append(dLat).append('|').append(dLng);
        if (items != null) {
            for (OrderDtos.OrderItemInput item : items) {
                sb.append('|').append(item.name()).append(':').append(item.quantity()).append(':').append(item.unitPrice());
            }
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public OrderDtos.OrderResponse buildResponse(OrderEntity order, RiderEntity rider) {
        List<OrderItemEntity> items = orderItemRepository.findByOrderId(order.getId());
        List<OrderStatusHistoryEntity> history = historyRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        return toResponse(order, rider, items, history);
    }

    private OrderDtos.OrderResponse toResponse(OrderEntity o, RiderEntity rider,
                                               List<OrderItemEntity> items,
                                               List<OrderStatusHistoryEntity> history) {
        OrderDtos.RiderSummary riderSummary = rider == null ? null : new OrderDtos.RiderSummary(
                rider.getId(), rider.isOnline(), rider.getLastLat(), rider.getLastLng(), rider.getLastSeenAt());
        Long eta = etaCalculator.estimateEtaSeconds(o, rider);

        return new OrderDtos.OrderResponse(
                o.getId(),
                o.getStatus(),
                o.getTotal().setScale(2, RoundingMode.HALF_UP),
                o.getPaymentStatus(),
                o.getCustomerId(),
                o.getRestaurantId(),
                o.getAssignedRiderId(),
                riderSummary,
                new OrderDtos.LocationPoint(o.getPickupLat(), o.getPickupLng()),
                new OrderDtos.LocationPoint(o.getDropoffLat(), o.getDropoffLng()),
                eta,
                o.getDelayReason(),
                items.stream().map(i -> new OrderDtos.OrderItemResponse(
                        i.getId(), i.getName(), i.getQuantity(), i.getUnitPrice())).toList(),
                history.stream().map(h -> new OrderDtos.StatusHistoryResponse(
                        h.getFromStatus(), h.getToStatus(), h.getChangedByRole(), h.getReason(), h.getCreatedAt())).toList(),
                o.getPaidAt(),
                o.getAcceptedAt(),
                o.getReadyAt(),
                o.getAssignedAt(),
                o.getPickedUpAt(),
                o.getDeliveredAt(),
                o.getCancelledAt(),
                o.getCancellationReason(),
                o.getCreatedAt(),
                o.getUpdatedAt()
        );
    }
}
