package com.tomato.location;

import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.auth.Role;
import com.tomato.auth.UserPrincipal;
import com.tomato.common.ApiException;
import com.tomato.common.DomainEvents;
import com.tomato.common.GeoUtils;
import com.tomato.config.AppProperties;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RiderLocationService {
    private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);
    private static final List<OrderStatus> ACTIVE_TRACKING_STATUSES = List.of(OrderStatus.READY, OrderStatus.PICKED_UP);

    public record LocationUpdateRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @DecimalMin("0.0") @DecimalMax("360.0") Double heading,
            @JsonProperty("speed_mps") @JsonAlias("speedMps") @DecimalMin("0.0") Double speedMps
    ) {}

    private record LastHistoryPoint(double lat, double lng, long epochSecond) {}

    public record LocationUpdateResponse(
            UUID riderId,
            double lat,
            double lng,
            boolean online,
            Instant lastSeenAt,
            int activeOrdersCount
    ) {}

    private final RiderRepository riderRepository;
    private final RiderLocationHistoryRepository historyRepository;
    private final OrderRepository orderRepository;
    private final RiderSpatialIndex spatialIndex;
    private final AppProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    // In-memory write-throttle cache so high-frequency 5s pings avoid a SELECT per ping
    private final ConcurrentHashMap<UUID, LastHistoryPoint> lastHistoryCache = new ConcurrentHashMap<>();

    public RiderLocationService(RiderRepository riderRepository,
                                RiderLocationHistoryRepository historyRepository,
                                OrderRepository orderRepository,
                                RiderSpatialIndex spatialIndex,
                                AppProperties properties,
                                ApplicationEventPublisher eventPublisher) {
        this.riderRepository = riderRepository;
        this.historyRepository = historyRepository;
        this.orderRepository = orderRepository;
        this.spatialIndex = spatialIndex;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public LocationUpdateResponse updateLocation(UserPrincipal principal, UUID riderId, LocationUpdateRequest req) {
        if (principal.role() != Role.ADMIN) {
            if (principal.role() != Role.RIDER || !riderId.equals(principal.actorId())) {
                throw ApiException.forbidden("FORBIDDEN", "Only the rider themselves or an admin can update rider location");
            }
        }
        GeoUtils.validateCoordinates(req.lat(), req.lng());

        RiderEntity rider = riderRepository.findById(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId));

        Instant now = Instant.now();
        rider.setLastLat(req.lat());
        rider.setLastLng(req.lng());
        rider.setHeading(req.heading());
        rider.setSpeedMps(req.speedMps());
        rider.setOnline(true);
        rider.setLastSeenAt(now);
        rider.setUpdatedAt(now);
        riderRepository.save(rider);

        spatialIndex.upsertRiderLocation(rider.getId(), req.lat(), req.lng());
        maybeArchiveHistory(rider.getId(), req, now);

        List<OrderEntity> activeOrders = orderRepository.findByAssignedRiderIdAndStatusIn(rider.getId(), ACTIVE_TRACKING_STATUSES);

        eventPublisher.publishEvent(new DomainEvents.RiderLocationUpdatedEvent(
                rider.getId(), req.lat(), req.lng(), req.heading(), req.speedMps(), now));

        return new LocationUpdateResponse(rider.getId(), req.lat(), req.lng(), true, now, activeOrders.size());
    }

    private void maybeArchiveHistory(UUID riderId, LocationUpdateRequest req, Instant now) {
        long minIntervalSec = properties.dispatch().locationHistoryMinIntervalSeconds();
        long nowEpoch = now.getEpochSecond();
        LastHistoryPoint cached = lastHistoryCache.get(riderId);
        if (cached != null) {
            long elapsed = nowEpoch - cached.epochSecond();
            double movedMeters = GeoUtils.haversineMeters(cached.lat(), cached.lng(), req.lat(), req.lng());
            if (elapsed < minIntervalSec && movedMeters < 50.0) {
                return;
            }
        }
        historyRepository.save(new RiderLocationHistoryEntity(
                UUID.randomUUID(), riderId, req.lat(), req.lng(), req.heading(), req.speedMps(), now));
        lastHistoryCache.put(riderId, new LastHistoryPoint(req.lat(), req.lng(), nowEpoch));
    }

    @Scheduled(fixedDelayString = "${app.dispatch.rider-offline-sweep-interval-ms:5000}")
    @Transactional
    public int sweepSilentRidersOffline() {
        Instant now = Instant.now();
        Instant cutoff = now.minusSeconds(properties.dispatch().riderOfflineSeconds());
        List<UUID> staleIds = riderRepository.findStaleOnlineRiderIds(cutoff);
        if (staleIds.isEmpty()) {
            return 0;
        }
        int updated = riderRepository.markSilentRidersOffline(cutoff, now);
        for (UUID id : staleIds) {
            spatialIndex.removeRider(id);
            lastHistoryCache.remove(id);
        }
        if (updated > 0) {
            log.info("Marked {} silent rider(s) offline (cutoff={}s)", updated, properties.dispatch().riderOfflineSeconds());
        }
        return updated;
    }
}
