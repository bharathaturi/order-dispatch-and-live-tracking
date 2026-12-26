package com.tomato.location;

import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.common.GeoUtils;
import com.tomato.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Multi-tier spatial index supporting:
 * 1. Optional Redis GEO hot path (when REDIS_ENABLED=true, e.g. Upstash Redis)
 * 2. PostgreSQL + PostGIS GIST index (only when postgis extension AND `location` column exist)
 * 3. PostgreSQL built-in `cube` + `earthdistance` GIST index (works natively on pgAdmin PG 17-19 & cloud Postgres)
 * 4. Bounding-box SQL + exact Haversine fallback (H2 dev/test or Postgres without spatial extensions)
 */
@Component
public class RiderSpatialIndex {
    private static final Logger log = LoggerFactory.getLogger(RiderSpatialIndex.class);

    public enum DbSpatialMode {
        POSTGIS,
        EARTHDISTANCE,
        SQL_HAVERSINE
    }

    public record RiderCandidate(UUID riderId, double distanceMeters) {}

    private final RiderRepository riderRepository;
    private final JdbcTemplate jdbcTemplate;
    private final AppProperties properties;
    private final RedisGeoService redisGeoService;
    private final boolean postgres;
    private final DbSpatialMode spatialMode;

    public RiderSpatialIndex(RiderRepository riderRepository,
                             JdbcTemplate jdbcTemplate,
                             DataSource dataSource,
                             AppProperties properties,
                             ObjectProvider<RedisGeoService> redisGeoProvider) {
        this.riderRepository = riderRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
        this.redisGeoService = redisGeoProvider.getIfAvailable();
        this.postgres = detectPostgres(dataSource);
        this.spatialMode = this.postgres ? detectPostgresSpatialMode(dataSource) : DbSpatialMode.SQL_HAVERSINE;
        log.info("Spatial index initialized: db={}, spatialMode={}, redisGeo={}",
                postgres ? "postgresql" : "h2",
                spatialMode,
                redisGeoService != null ? "enabled" : "disabled");
    }

    public boolean isPostgres() {
        return postgres;
    }

    public DbSpatialMode getSpatialMode() {
        return spatialMode;
    }

    public void upsertRiderLocation(UUID riderId, double lat, double lng) {
        if (spatialMode == DbSpatialMode.POSTGIS) {
            jdbcTemplate.update(
                    "UPDATE riders SET location = ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography WHERE id = ?",
                    lng, lat, riderId
            );
        }
        if (redisGeoService != null) {
            redisGeoService.updateLocation(riderId, lat, lng, properties.dispatch().riderOfflineSeconds());
        }
    }

    public void upsertRestaurantLocation(UUID restaurantId, double lat, double lng) {
        if (spatialMode == DbSpatialMode.POSTGIS) {
            jdbcTemplate.update(
                    "UPDATE restaurants SET location = ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography WHERE id = ?",
                    lng, lat, restaurantId
            );
        }
    }

    public void removeRider(UUID riderId) {
        if (redisGeoService != null) {
            redisGeoService.removeRider(riderId);
        }
    }

    public List<RiderCandidate> findNearestAvailableRiders(double lat, double lng,
                                                           double radiusMeters,
                                                           Instant onlineCutoff,
                                                           Set<UUID> excludedRiderIds,
                                                           int limit) {
        if (redisGeoService != null) {
            List<RiderCandidate> redisHits = redisGeoService.findNearbyAlive(lat, lng, radiusMeters, limit);
            if (!redisHits.isEmpty()) {
                List<RiderCandidate> verified = redisHits.stream()
                        .filter(c -> !excludedRiderIds.contains(c.riderId()))
                        .filter(c -> isRiderEligibleInDb(c.riderId(), onlineCutoff))
                        .limit(limit)
                        .toList();
                if (!verified.isEmpty()) {
                    return verified;
                }
            }
        }

        return switch (spatialMode) {
            case POSTGIS -> findViaPostGis(lat, lng, radiusMeters, onlineCutoff, excludedRiderIds, limit);
            case EARTHDISTANCE -> findViaEarthDistance(lat, lng, radiusMeters, onlineCutoff, excludedRiderIds, limit);
            case SQL_HAVERSINE -> findViaBoundingBox(lat, lng, radiusMeters, onlineCutoff, excludedRiderIds, limit);
        };
    }

    private boolean isRiderEligibleInDb(UUID riderId, Instant onlineCutoff) {
        return riderRepository.findById(riderId)
                .map(r -> r.isOnline()
                        && r.getLastSeenAt() != null
                        && !r.getLastSeenAt().isBefore(onlineCutoff)
                        && r.getActiveLoad() < r.getCapacity())
                .orElse(false);
    }

    private List<RiderCandidate> findViaPostGis(double lat, double lng, double radiusMeters,
                                                Instant onlineCutoff, Set<UUID> excludedRiderIds, int limit) {
        int queryLimit = Math.max(limit + excludedRiderIds.size() + 10, 25);
        List<RiderCandidate> rows = jdbcTemplate.query(
                """
                SELECT id,
                       ST_Distance(location, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography) AS distance_meters
                FROM riders
                WHERE online = TRUE
                  AND last_seen_at >= ?
                  AND active_load < capacity
                  AND location IS NOT NULL
                  AND ST_DWithin(location, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, ?)
                ORDER BY distance_meters ASC
                LIMIT ?
                """,
                (rs, rowNum) -> new RiderCandidate(
                        rs.getObject("id", UUID.class),
                        rs.getDouble("distance_meters")
                ),
                lng, lat, Timestamp.from(onlineCutoff), lng, lat, radiusMeters, queryLimit
        );

        return rows.stream()
                .filter(c -> !excludedRiderIds.contains(c.riderId()))
                .limit(limit)
                .toList();
    }

    private List<RiderCandidate> findViaEarthDistance(double lat, double lng, double radiusMeters,
                                                      Instant onlineCutoff, Set<UUID> excludedRiderIds, int limit) {
        int queryLimit = Math.max(limit + excludedRiderIds.size() + 10, 25);
        List<RiderCandidate> rows = jdbcTemplate.query(
                """
                SELECT id,
                       earth_distance(ll_to_earth(?, ?), ll_to_earth(last_lat, last_lng)) AS distance_meters
                FROM riders
                WHERE online = TRUE
                  AND last_seen_at >= ?
                  AND active_load < capacity
                  AND last_lat IS NOT NULL
                  AND last_lng IS NOT NULL
                  AND earth_box(ll_to_earth(?, ?), ?) @> ll_to_earth(last_lat, last_lng)
                  AND earth_distance(ll_to_earth(?, ?), ll_to_earth(last_lat, last_lng)) <= ?
                ORDER BY distance_meters ASC
                LIMIT ?
                """,
                (rs, rowNum) -> new RiderCandidate(
                        rs.getObject("id", UUID.class),
                        rs.getDouble("distance_meters")
                ),
                lat, lng, Timestamp.from(onlineCutoff), lat, lng, radiusMeters, lat, lng, radiusMeters, queryLimit
        );

        return rows.stream()
                .filter(c -> !excludedRiderIds.contains(c.riderId()))
                .limit(limit)
                .toList();
    }

    private List<RiderCandidate> findViaBoundingBox(double lat, double lng, double radiusMeters,
                                                    Instant onlineCutoff, Set<UUID> excludedRiderIds, int limit) {
        double latDelta = GeoUtils.latDeltaForMeters(radiusMeters * 1.05);
        double lngDelta = GeoUtils.lngDeltaForMeters(radiusMeters * 1.05, lat);
        List<RiderEntity> candidates = riderRepository.findOnlineCandidatesInBox(
                onlineCutoff,
                lat - latDelta, lat + latDelta,
                lng - lngDelta, lng + lngDelta
        );
        return candidates.stream()
                .filter(r -> r.getLastLat() != null && r.getLastLng() != null)
                .filter(r -> !excludedRiderIds.contains(r.getId()))
                .map(r -> new RiderCandidate(r.getId(),
                        GeoUtils.haversineMeters(lat, lng, r.getLastLat(), r.getLastLng())))
                .filter(c -> c.distanceMeters() <= radiusMeters)
                .sorted(Comparator.comparingDouble(RiderCandidate::distanceMeters))
                .limit(limit)
                .toList();
    }

    private static boolean detectPostgres(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase().contains("postgresql");
        } catch (Exception ex) {
            return false;
        }
    }

    private static DbSpatialMode detectPostgresSpatialMode(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            boolean hasPostgis = hasExtension(conn, "postgis")
                    && hasColumn(conn, "riders", "location")
                    && hasColumn(conn, "restaurants", "location");
            if (hasPostgis) {
                return DbSpatialMode.POSTGIS;
            }
            if (hasExtension(conn, "earthdistance") && hasExtension(conn, "cube")) {
                return DbSpatialMode.EARTHDISTANCE;
            }
        } catch (Exception ex) {
            log.warn("Spatial extension detection failed, defaulting to SQL Haversine: {}", ex.getMessage());
        }
        return DbSpatialMode.SQL_HAVERSINE;
    }

    private static boolean hasExtension(Connection conn, String extName) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM pg_extension WHERE extname = ?")) {
            ps.setString(1, extName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (Exception ex) {
            return false;
        }
    }

    private static boolean hasColumn(Connection conn, String table, String column) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (Exception ex) {
            return false;
        }
    }
}
