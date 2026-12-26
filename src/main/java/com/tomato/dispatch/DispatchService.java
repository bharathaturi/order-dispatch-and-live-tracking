package com.tomato.dispatch;

import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.auth.Role;
import com.tomato.auth.UserPrincipal;
import com.tomato.common.ApiException;
import com.tomato.common.DomainEvents;
import com.tomato.config.AppProperties;
import com.tomato.location.RiderSpatialIndex;
import com.tomato.order.EtaCalculator;
import com.tomato.order.OrderDtos;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class DispatchService {
    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final List<DispatchJobStatus> ACTIVE_JOB_STATUSES =
            List.of(DispatchJobStatus.PENDING, DispatchJobStatus.PROCESSING);
    private static final int CANDIDATE_SCAN_LIMIT = 150;

    private final DispatchJobRepository jobRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final RiderSpatialIndex spatialIndex;
    private final EtaCalculator etaCalculator;
    private final AppProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate txTemplate;

    public DispatchService(DispatchJobRepository jobRepository,
                           DispatchOfferRepository offerRepository,
                           OrderRepository orderRepository,
                           RiderRepository riderRepository,
                           RiderSpatialIndex spatialIndex,
                           EtaCalculator etaCalculator,
                           AppProperties properties,
                           ApplicationEventPublisher eventPublisher,
                           PlatformTransactionManager transactionManager) {
        this.jobRepository = jobRepository;
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.spatialIndex = spatialIndex;
        this.etaCalculator = etaCalculator;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional(readOnly = true)
    public DispatchDtos.OfferListResponse getActiveOffers(UserPrincipal principal, UUID riderId) {
        assertRiderOrAdmin(principal, riderId);
        if (!riderRepository.existsById(riderId)) {
            throw ApiException.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId);
        }
        Instant now = Instant.now();
        List<DispatchOfferEntity> offers = offerRepository.findActiveOffersForRider(riderId, now);
        List<DispatchDtos.OfferItem> items = offers.stream()
                .map(o -> {
                    OrderEntity order = orderRepository.findById(o.getOrderId()).orElse(null);
                    return new DispatchDtos.OfferItem(
                            o.getId(),
                            o.getOrderId(),
                            o.getStatus(),
                            o.getDistanceMeters(),
                            o.getExpiresAt(),
                            order != null ? new OrderDtos.LocationPoint(order.getPickupLat(), order.getPickupLng()) : null,
                            order != null ? new OrderDtos.LocationPoint(order.getDropoffLat(), order.getDropoffLng()) : null
                    );
                })
                .toList();
        return new DispatchDtos.OfferListResponse(items);
    }

    private record AcceptOutcome(
            DispatchDtos.AcceptOfferResponse success,
            ApiException error,
            UUID requeueOrderId
    ) {}

    /**
     * Race-safe offer acceptance.
     * Uses TransactionTemplate so that if a rider accepts AFTER the 30s timeout,
     * the offer expiry + re-queue to the next nearest rider COMMITS cleanly before
     * returning 409 OFFER_EXPIRED to the caller (never rolled back by the thrown exception).
     *
     * Always acquires locks in canonical order: orders -> riders -> dispatch_offers.
     */
    public DispatchDtos.AcceptOfferResponse acceptOffer(UserPrincipal principal, UUID riderId, UUID offerId) {
        assertRiderOrAdmin(principal, riderId);

        AcceptOutcome outcome = txTemplate.execute(status -> executeAcceptLocked(riderId, offerId));
        if (outcome == null) {
            throw ApiException.conflict("OFFER_CONFLICT", "Could not process offer acceptance");
        }
        if (outcome.requeueOrderId() != null) {
            eventPublisher.publishEvent(new DomainEvents.DispatchRequestedEvent(outcome.requeueOrderId()));
        }
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return outcome.success();
    }

    private AcceptOutcome executeAcceptLocked(UUID riderId, UUID offerId) {
        // Read orderId first (without locking offer before order to preserve strict global lock ordering)
        DispatchOfferEntity offerRef = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));
        if (!offerRef.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "This offer does not belong to rider " + riderId);
        }

        // Canonical lock 1: ORDER
        OrderEntity order = orderRepository.findByIdForUpdate(offerRef.getOrderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + offerRef.getOrderId()));

        // Canonical lock 2: RIDER
        RiderEntity rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId));

        // Canonical lock 3: OFFER
        DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));

        Instant now = Instant.now();

        // Idempotent retry by the exact same winning rider
        if (offer.getStatus() == DispatchOfferStatus.ACCEPTED && riderId.equals(order.getAssignedRiderId())) {
            Long eta = etaCalculator.estimateEtaSeconds(order, rider);
            return new AcceptOutcome(
                    new DispatchDtos.AcceptOfferResponse(
                            offer.getId(), order.getId(), rider.getId(), DispatchOfferStatus.ACCEPTED,
                            rider.getActiveLoad(), rider.getCapacity(), eta
                    ),
                    null,
                    null
            );
        }

        if (order.getStatus() != OrderStatus.READY) {
            return new AcceptOutcome(null, ApiException.conflict("INVALID_ORDER_STATE",
                    "Order is no longer waiting for pickup assignment (status: " + order.getStatus() + ")"), null);
        }
        if (order.getAssignedRiderId() != null) {
            return new AcceptOutcome(null, ApiException.conflict("ORDER_ALREADY_ASSIGNED",
                    "Order has already been assigned to another rider"), null);
        }
        if (offer.getStatus() == DispatchOfferStatus.EXPIRED || !offer.getExpiresAt().isAfter(now)) {
            UUID requeueOrderId = null;
            if (offer.getStatus() == DispatchOfferStatus.PENDING) {
                offer.setStatus(DispatchOfferStatus.EXPIRED);
                offer.setRespondedAt(now);
                offerRepository.save(offer);
                order.setDelayReason("DISPATCH_OFFER_TIMEOUT");
                order.setUpdatedAt(now);
                orderRepository.save(order);
                enqueueDispatchJobIfMissing(order.getId(), offer.getRoundNumber(), now);
                requeueOrderId = order.getId();
                log.info("Late accept rejected & offer expired cleanly: offer={} order={} rider={}",
                        offer.getId(), order.getId(), rider.getId());
            }
            return new AcceptOutcome(null, ApiException.conflict("OFFER_EXPIRED", "Offer expired before acceptance"), requeueOrderId);
        }
        if (offer.getStatus() != DispatchOfferStatus.PENDING) {
            return new AcceptOutcome(null, ApiException.conflict("OFFER_NOT_PENDING",
                    "Offer is no longer pending (status: " + offer.getStatus() + ")"), null);
        }
        if (rider.getActiveLoad() >= rider.getCapacity()) {
            offer.setStatus(DispatchOfferStatus.DECLINED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            enqueueDispatchJobIfMissing(order.getId(), offer.getRoundNumber(), now);
            return new AcceptOutcome(null, ApiException.conflict("RIDER_AT_CAPACITY",
                    "Rider has reached maximum carrying capacity (" + rider.getActiveLoad() + "/" + rider.getCapacity() + ")"),
                    order.getId());
        }

        // Atomic assignment mutation
        offer.setStatus(DispatchOfferStatus.ACCEPTED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);

        // Cancel any other lingering pending offers for safety (unique partial index also guards this on Postgres)
        for (DispatchOfferEntity other : offerRepository.findPendingOffersForOrder(order.getId())) {
            if (!other.getId().equals(offer.getId())) {
                other.setStatus(DispatchOfferStatus.CANCELLED);
                other.setRespondedAt(now);
                offerRepository.save(other);
            }
        }

        order.setAssignedRiderId(rider.getId());
        order.setAssignedAt(now);
        order.setDelayReason(null);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        rider.setActiveLoad(rider.getActiveLoad() + 1);
        rider.setUpdatedAt(now);
        riderRepository.save(rider);

        jobRepository.completeActiveJobsForOrder(order.getId(), ACTIVE_JOB_STATUSES, DispatchJobStatus.DONE, now);

        eventPublisher.publishEvent(new DomainEvents.OrderAssignedEvent(
                order.getId(), rider.getId(), rider.getLastLat(), rider.getLastLng(), now));

        Long eta = etaCalculator.estimateEtaSeconds(order, rider);
        log.info("Offer accepted: order={} rider={} load={}/{} offer={}",
                order.getId(), rider.getId(), rider.getActiveLoad(), rider.getCapacity(), offer.getId());
        return new AcceptOutcome(
                new DispatchDtos.AcceptOfferResponse(
                        offer.getId(), order.getId(), rider.getId(), DispatchOfferStatus.ACCEPTED,
                        rider.getActiveLoad(), rider.getCapacity(), eta
                ),
                null,
                null
        );
    }

    @Transactional
    public DispatchDtos.DeclineOfferResponse declineOffer(UserPrincipal principal, UUID riderId, UUID offerId) {
        assertRiderOrAdmin(principal, riderId);

        DispatchOfferEntity offerRef = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));
        if (!offerRef.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "This offer does not belong to rider " + riderId);
        }

        OrderEntity order = orderRepository.findByIdForUpdate(offerRef.getOrderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + offerRef.getOrderId()));
        DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));

        if (offer.getStatus() != DispatchOfferStatus.PENDING) {
            throw ApiException.conflict("OFFER_NOT_PENDING", "Offer cannot be declined in status " + offer.getStatus());
        }

        Instant now = Instant.now();
        offer.setStatus(DispatchOfferStatus.DECLINED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);

        if (order.getStatus() == OrderStatus.READY && order.getAssignedRiderId() == null) {
            enqueueDispatchJobIfMissing(order.getId(), offer.getRoundNumber(), now);
            eventPublisher.publishEvent(new DomainEvents.DispatchRequestedEvent(order.getId()));
        }

        return new DispatchDtos.DeclineOfferResponse(offer.getId(), order.getId(), riderId, DispatchOfferStatus.DECLINED);
    }

    /**
     * Executes a single claimed dispatch job from the durable outbox queue.
     * Reserves slots across active_load + unexpired PENDING offers so bursts of
     * hundreds of READY orders spread cleanly across all nearby riders without
     * piling onto the single nearest rider.
     */
    @Transactional
    public void processClaimedJob(UUID jobId) {
        DispatchJobEntity job = jobRepository.findById(jobId).orElse(null);
        if (job == null || job.getStatus() != DispatchJobStatus.PROCESSING) {
            return;
        }

        Instant now = Instant.now();
        Optional<OrderEntity> orderOpt = orderRepository.findByIdForUpdate(job.getOrderId());
        if (orderOpt.isEmpty()) {
            finishJob(job, DispatchJobStatus.CANCELLED, "Order deleted", now);
            return;
        }
        OrderEntity order = orderOpt.get();

        if (order.getStatus() != OrderStatus.READY || order.getAssignedRiderId() != null) {
            finishJob(job, DispatchJobStatus.DONE, null, now);
            return;
        }

        // If a pending unexpired offer already exists for this order, do not create a second one.
        List<DispatchOfferEntity> pendingOffers = offerRepository.findPendingOffersForOrder(order.getId());
        boolean hasLiveOffer = pendingOffers.stream().anyMatch(o -> o.getExpiresAt().isAfter(now));
        if (hasLiveOffer) {
            finishJob(job, DispatchJobStatus.DONE, null, now);
            return;
        }
        // Clean up any just-expired offer we see under lock
        for (DispatchOfferEntity stale : pendingOffers) {
            stale.setStatus(DispatchOfferStatus.EXPIRED);
            stale.setRespondedAt(now);
            offerRepository.save(stale);
        }

        int currentRound = Math.max(job.getCurrentRound(), offerRepository.findCurrentRoundForOrder(order.getId()));
        Set<UUID> excluded = new HashSet<>(offerRepository.findOfferedRiderIdsInRound(order.getId(), currentRound));
        Instant onlineCutoff = now.minusSeconds(properties.dispatch().riderOfflineSeconds());

        List<RiderSpatialIndex.RiderCandidate> candidates = findNearestCandidates(
                order.getPickupLat(), order.getPickupLng(), onlineCutoff, excluded);

        // Pre-filter riders who already have reserved pending offers filling their capacity,
        // so we lock AT MOST ONE rider row per transaction (making AB-BA deadlocks impossible).
        RiderSpatialIndex.RiderCandidate chosenCandidate = pickFirstUnreservedCandidate(candidates, now);

        if (chosenCandidate == null) {
            int attempts = job.getAttemptCount() + 1;
            job.setAttemptCount(attempts);
            if (attempts >= properties.dispatch().maxAttempts()) {
                order.setDelayReason("NO_RIDER_AVAILABLE");
                order.setUpdatedAt(now);
                orderRepository.save(order);
                finishJob(job, DispatchJobStatus.FAILED, "No available rider within radius after " + attempts + " attempts", now);
                log.warn("Dispatch exhausted attempts for order {}", order.getId());
                return;
            }
            if (!excluded.isEmpty() && candidates.isEmpty()) {
                job.setCurrentRound(currentRound + 1);
            }
            order.setDelayReason("NO_RIDER_AVAILABLE");
            order.setUpdatedAt(now);
            orderRepository.save(order);
            job.setStatus(DispatchJobStatus.PENDING);
            job.setLockedAt(null);
            job.setLockedBy(null);
            job.setLastError("No eligible rider with free slot currently available; retrying in round " + job.getCurrentRound());
            job.setNextRunAt(now.plusSeconds(properties.dispatch().retryDelaySeconds()));
            job.setUpdatedAt(now);
            jobRepository.save(job);
            return;
        }

        // Canonical lock 2: strictly ONE RIDER row
        RiderEntity chosenRider = riderRepository.findByIdForUpdate(chosenCandidate.riderId()).orElse(null);
        double chosenDistance = chosenCandidate.distanceMeters();
        if (chosenRider == null || !chosenRider.isOnline()
                || chosenRider.getLastSeenAt() == null || chosenRider.getLastSeenAt().isBefore(onlineCutoff)
                || chosenRider.getActiveLoad() + offerRepository.countActivePendingOffersForRider(chosenRider.getId(), now) >= chosenRider.getCapacity()) {
            // Concurrent worker just reserved that rider's last slot: re-queue immediately with 0s delay
            job.setStatus(DispatchJobStatus.PENDING);
            job.setLockedAt(null);
            job.setLockedBy(null);
            job.setNextRunAt(now);
            job.setUpdatedAt(now);
            jobRepository.save(job);
            eventPublisher.publishEvent(new DomainEvents.DispatchRequestedEvent(order.getId()));
            return;
        }

        Instant expiresAt = now.plusSeconds(properties.dispatch().offerTimeoutSeconds());
        DispatchOfferEntity offer = new DispatchOfferEntity(
                UUID.randomUUID(), order.getId(), chosenRider.getId(), chosenDistance, currentRound, now, expiresAt);
        try {
            offerRepository.saveAndFlush(offer);
            if ("NO_RIDER_AVAILABLE".equals(order.getDelayReason())) {
                order.setDelayReason(null);
                order.setUpdatedAt(now);
                orderRepository.save(order);
            }
            finishJob(job, DispatchJobStatus.DONE, null, now);
            log.info("Dispatched offer {} for order {} -> rider {} (dist={}m, round={}, expires={})",
                    offer.getId(), order.getId(), chosenRider.getId(), Math.round(chosenDistance), currentRound, expiresAt);
        } catch (DataIntegrityViolationException concurrentOffer) {
            finishJob(job, DispatchJobStatus.DONE, null, now);
        }
    }

    private RiderSpatialIndex.RiderCandidate pickFirstUnreservedCandidate(
            List<RiderSpatialIndex.RiderCandidate> candidates, Instant now) {
        if (candidates.isEmpty()) {
            return null;
        }
        List<UUID> ids = candidates.stream().map(RiderSpatialIndex.RiderCandidate::riderId).toList();
        java.util.Map<UUID, Long> pendingByRider = new java.util.HashMap<>();
        for (Object[] row : offerRepository.countActivePendingOffersByRiders(ids, now)) {
            pendingByRider.put((UUID) row[0], ((Number) row[1]).longValue());
        }
        java.util.Map<UUID, RiderEntity> ridersById = new java.util.HashMap<>();
        for (RiderEntity r : riderRepository.findAllById(ids)) {
            ridersById.put(r.getId(), r);
        }
        for (RiderSpatialIndex.RiderCandidate c : candidates) {
            RiderEntity r = ridersById.get(c.riderId());
            if (r == null) continue;
            long reserved = pendingByRider.getOrDefault(r.getId(), 0L);
            if (r.getActiveLoad() + reserved < r.getCapacity()) {
                return c;
            }
        }
        return null;
    }

    private List<RiderSpatialIndex.RiderCandidate> findNearestCandidates(
            double lat, double lng, Instant onlineCutoff, Set<UUID> excluded) {
        double baseRadiusMeters = properties.dispatch().radiusKm() * 1000.0;
        double maxRadiusMeters = Math.max(baseRadiusMeters, properties.dispatch().maxRadiusKm() * 1000.0);

        List<RiderSpatialIndex.RiderCandidate> near = spatialIndex.findNearestAvailableRiders(
                lat, lng, baseRadiusMeters, onlineCutoff, excluded, CANDIDATE_SCAN_LIMIT);
        if (!near.isEmpty()) {
            return near;
        }
        if (maxRadiusMeters > baseRadiusMeters) {
            return spatialIndex.findNearestAvailableRiders(
                    lat, lng, maxRadiusMeters, onlineCutoff, excluded, CANDIDATE_SCAN_LIMIT);
        }
        return List.of();
    }

    @Transactional
    public int expireOverdueOffers() {
        Instant now = Instant.now();
        List<DispatchOfferEntity> expired = offerRepository.findExpiredPendingOffers(now);
        int count = 0;
        for (DispatchOfferEntity offerRef : expired) {
            OrderEntity order = orderRepository.findByIdForUpdate(offerRef.getOrderId()).orElse(null);
            DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerRef.getId()).orElse(null);
            if (offer == null || offer.getStatus() != DispatchOfferStatus.PENDING || offer.getExpiresAt().isAfter(now)) {
                continue;
            }
            offer.setStatus(DispatchOfferStatus.EXPIRED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            count++;

            if (order != null && order.getStatus() == OrderStatus.READY && order.getAssignedRiderId() == null) {
                order.setDelayReason("DISPATCH_OFFER_TIMEOUT");
                order.setUpdatedAt(now);
                orderRepository.save(order);
                enqueueDispatchJobIfMissing(order.getId(), offer.getRoundNumber(), now);
                eventPublisher.publishEvent(new DomainEvents.DispatchRequestedEvent(order.getId()));
                log.info("Offer {} expired for order {} (rider {}); re-queued for next nearest rider",
                        offer.getId(), order.getId(), offer.getRiderId());
            }
        }
        return count;
    }

    private void enqueueDispatchJobIfMissing(UUID orderId, int roundNumber, Instant now) {
        if (!jobRepository.existsByOrderIdAndStatusIn(orderId, ACTIVE_JOB_STATUSES)) {
            try {
                jobRepository.saveAndFlush(new DispatchJobEntity(UUID.randomUUID(), orderId, roundNumber, now));
            } catch (DataIntegrityViolationException ignored) {
                // Another thread already enqueued a job for this order
            }
        }
    }

    private void finishJob(DispatchJobEntity job, DispatchJobStatus status, String error, Instant now) {
        job.setStatus(status);
        job.setLastError(error);
        job.setLockedAt(null);
        job.setLockedBy(null);
        job.setUpdatedAt(now);
        jobRepository.save(job);
    }

    private void assertRiderOrAdmin(UserPrincipal principal, UUID riderId) {
        if (principal.role() != Role.ADMIN) {
            if (principal.role() != Role.RIDER || !riderId.equals(principal.actorId())) {
                throw ApiException.forbidden("FORBIDDEN", "Only the rider themselves or an admin can access this rider resource");
            }
        }
    }
}
