package com.tomato.location;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Redis GEO hot-path index (enabled when REDIS_ENABLED=true, e.g. Upstash Redis or Docker Compose).
 * Uses:
 *  - Sorted set GEO key: `riders:geo`
 *  - Per-rider heartbeat TTL key: `riders:alive:<riderId>` (expires in 60s if silent)
 */
@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class RedisGeoService {
    private static final Logger log = LoggerFactory.getLogger(RedisGeoService.class);
    private static final String GEO_KEY = "riders:geo";
    private static final String ALIVE_PREFIX = "riders:alive:";

    private final StringRedisTemplate redisTemplate;

    public RedisGeoService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void updateLocation(UUID riderId, double lat, double lng, long offlineSeconds) {
        try {
            // Redis GEO takes (longitude, latitude)
            redisTemplate.opsForGeo().add(GEO_KEY, new Point(lng, lat), riderId.toString());
            redisTemplate.opsForValue().set(ALIVE_PREFIX + riderId, "1", Duration.ofSeconds(offlineSeconds));
        } catch (Exception ex) {
            log.warn("Redis GEO update failed for rider {}: {}", riderId, ex.getMessage());
        }
    }

    public void removeRider(UUID riderId) {
        try {
            redisTemplate.opsForGeo().remove(GEO_KEY, riderId.toString());
            redisTemplate.delete(ALIVE_PREFIX + riderId);
        } catch (Exception ex) {
            log.warn("Redis GEO remove failed for rider {}: {}", riderId, ex.getMessage());
        }
    }

    public List<RiderSpatialIndex.RiderCandidate> findNearbyAlive(double lat, double lng, double radiusMeters, int limit) {
        try {
            Circle within = new Circle(new Point(lng, lat), new Distance(radiusMeters / 1000.0, Metrics.KILOMETERS));
            RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                    .includeDistance()
                    .sortAscending()
                    .limit(Math.max(limit * 3, 25));

            GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().radius(GEO_KEY, within, args);
            if (results == null || results.getContent().isEmpty()) {
                return List.of();
            }

            List<String> aliveKeys = results.getContent().stream()
                    .map(r -> ALIVE_PREFIX + r.getContent().getName())
                    .toList();
            List<String> aliveFlags = redisTemplate.opsForValue().multiGet(aliveKeys);

            List<RiderSpatialIndex.RiderCandidate> out = new ArrayList<>();
            for (int i = 0; i < results.getContent().size(); i++) {
                boolean alive = aliveFlags != null && i < aliveFlags.size() && aliveFlags.get(i) != null;
                if (!alive) {
                    continue;
                }
                GeoResult<RedisGeoCommands.GeoLocation<String>> entry = results.getContent().get(i);
                UUID id = UUID.fromString(entry.getContent().getName());
                double distMeters = entry.getDistance() != null ? entry.getDistance().getValue() * 1000.0 : 0.0;
                out.add(new RiderSpatialIndex.RiderCandidate(id, distMeters));
            }
            return out;
        } catch (Exception ex) {
            log.warn("Redis GEO lookup failed, falling back to SQL/PostGIS: {}", ex.getMessage());
            return List.of();
        }
    }
}
