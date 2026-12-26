package com.tomato.eval;

import com.tomato.actor.*;
import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.common.GeoUtils;
import com.tomato.location.RiderSpatialIndex;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Automated evaluation bootstrap hook.
 * Gated strictly behind EVAL_ENABLED=true (`app.eval.enabled=true`).
 */
@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
@Tag(name = "Eval Test Hooks", description = "Enabled only when EVAL_ENABLED=true for automated test actor provisioning")
public class EvalController {

    public record NearPoint(double lat, double lng) {}

    public record EvalActorsRequest(
            @Min(0) @Max(500) Integer riders,
            @Min(0) @Max(200) Integer restaurants,
            @Min(0) @Max(500) Integer customers,
            NearPoint near,
            @Min(1) @Max(50) @com.fasterxml.jackson.annotation.JsonProperty("rider_capacity") @com.fasterxml.jackson.annotation.JsonAlias("riderCapacity") Integer riderCapacity
    ) {}

    public record EvalRider(UUID id, String token, int capacity) {}
    public record EvalActor(UUID id, String token) {}

    public record EvalActorsResponse(
            List<EvalRider> riders,
            List<EvalActor> restaurants,
            List<EvalActor> customers
    ) {}

    private final UserRepository userRepository;
    private final RiderRepository riderRepository;
    private final RestaurantRepository restaurantRepository;
    private final CustomerRepository customerRepository;
    private final RiderSpatialIndex spatialIndex;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public EvalController(UserRepository userRepository,
                          RiderRepository riderRepository,
                          RestaurantRepository restaurantRepository,
                          CustomerRepository customerRepository,
                          RiderSpatialIndex spatialIndex,
                          PasswordEncoder passwordEncoder,
                          JwtService jwtService) {
        this.userRepository = userRepository;
        this.riderRepository = riderRepository;
        this.restaurantRepository = restaurantRepository;
        this.customerRepository = customerRepository;
        this.spatialIndex = spatialIndex;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @PostMapping("/actors")
    @SecurityRequirements
    @Transactional
    @Operation(summary = "Provision test riders, restaurants, and customers near a coordinate with signed JWTs")
    public EvalActorsResponse createActors(@Valid @RequestBody EvalActorsRequest req) {
        int riderCount = req.riders() != null ? req.riders() : 0;
        int restaurantCount = req.restaurants() != null ? req.restaurants() : 0;
        int customerCount = req.customers() != null ? req.customers() : 0;
        int capacity = req.riderCapacity() != null ? req.riderCapacity() : 2;
        double baseLat = req.near() != null ? req.near().lat() : 12.9716;
        double baseLng = req.near() != null ? req.near().lng() : 77.5946;
        GeoUtils.validateCoordinates(baseLat, baseLng);

        Instant now = Instant.now();
        String batch = UUID.randomUUID().toString().substring(0, 8);
        // Hash once per batch for fast bulk actor creation (e.g. 100 riders in simulator)
        String dummyPasswordHash = passwordEncoder.encode("eval-pass-" + batch);

        List<EvalRider> riders = new ArrayList<>(riderCount);
        for (int i = 0; i < riderCount; i++) {
            UUID userId = UUID.randomUUID();
            UUID riderId = UUID.randomUUID();
            String email = "eval-rider-" + batch + "-" + i + "@tomato.local";
            userRepository.save(new UserEntity(userId, email, dummyPasswordHash, Role.RIDER, "Eval Rider " + i, now));

            // Place riders online near `near` with gentle deterministic ring jitter (~180m-400m)
            // so all are immediately inside dispatch radius without overlapping at distance 0.
            double angle = (2.0 * Math.PI * i) / Math.max(1, riderCount);
            double offsetMeters = 180.0 + (i % 5) * 45.0;
            double rLat = baseLat + GeoUtils.latDeltaForMeters(Math.sin(angle) * offsetMeters);
            double rLng = baseLng + GeoUtils.lngDeltaForMeters(Math.cos(angle) * offsetMeters, baseLat);

            riderRepository.saveAndFlush(new RiderEntity(riderId, userId, capacity, true, rLat, rLng, now, now));
            spatialIndex.upsertRiderLocation(riderId, rLat, rLng);

            String token = jwtService.issueToken(userId, email, Role.RIDER, riderId);
            riders.add(new EvalRider(riderId, token, capacity));
        }

        List<EvalActor> restaurants = new ArrayList<>(restaurantCount);
        for (int i = 0; i < restaurantCount; i++) {
            UUID userId = UUID.randomUUID();
            UUID restaurantId = UUID.randomUUID();
            String email = "eval-rest-" + batch + "-" + i + "@tomato.local";
            userRepository.save(new UserEntity(userId, email, dummyPasswordHash, Role.RESTAURANT, "Eval Kitchen " + i, now));

            double offset = i == 0 ? 0.0 : 50.0 * (i % 4);
            double lat = baseLat + GeoUtils.latDeltaForMeters(offset);
            double lng = baseLng + GeoUtils.lngDeltaForMeters(offset, baseLat);

            restaurantRepository.saveAndFlush(new RestaurantEntity(restaurantId, userId, "Eval Kitchen " + i, lat, lng, now));
            spatialIndex.upsertRestaurantLocation(restaurantId, lat, lng);

            String token = jwtService.issueToken(userId, email, Role.RESTAURANT, restaurantId);
            restaurants.add(new EvalActor(restaurantId, token));
        }

        List<EvalActor> customers = new ArrayList<>(customerCount);
        for (int i = 0; i < customerCount; i++) {
            UUID userId = UUID.randomUUID();
            UUID customerId = UUID.randomUUID();
            String email = "eval-cust-" + batch + "-" + i + "@tomato.local";
            userRepository.save(new UserEntity(userId, email, dummyPasswordHash, Role.CUSTOMER, "Eval Customer " + i, now));

            double lat = baseLat + GeoUtils.latDeltaForMeters(800.0 + (i % 5) * 150.0);
            double lng = baseLng + GeoUtils.lngDeltaForMeters(600.0 + (i % 5) * 150.0, baseLat);
            customerRepository.save(new CustomerEntity(customerId, userId, lat, lng, now));

            String token = jwtService.issueToken(userId, email, Role.CUSTOMER, customerId);
            customers.add(new EvalActor(customerId, token));
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }
}
