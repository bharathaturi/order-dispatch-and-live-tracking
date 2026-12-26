package com.tomato.auth;

import com.tomato.actor.*;
import com.tomato.common.ApiException;
import com.tomato.common.GeoUtils;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService {
    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserRepository userRepository,
                       CustomerRepository customerRepository,
                       RestaurantRepository restaurantRepository,
                       RiderRepository riderRepository,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthDtos.AuthResponse register(AuthDtos.RegisterRequest req) {
        String normalizedEmail = req.email().trim().toLowerCase(Locale.ROOT);
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw ApiException.conflict("EMAIL_EXISTS", "An account with this email already exists");
        }
        if (req.lat() != null || req.lng() != null) {
            if (req.lat() == null || req.lng() == null) {
                throw ApiException.badRequest("INVALID_COORDINATES", "Both lat and lng must be provided together");
            }
            GeoUtils.validateCoordinates(req.lat(), req.lng());
        }

        Instant now = Instant.now();
        UUID userId = UUID.randomUUID();
        UserEntity user = userRepository.save(new UserEntity(
                userId,
                normalizedEmail,
                passwordEncoder.encode(req.password()),
                req.role(),
                req.fullName().trim(),
                now
        ));

        UUID actorId = createRoleActor(user, req, now);
        String token = jwtService.issueToken(user.getId(), user.getEmail(), user.getRole(), actorId);
        return new AuthDtos.AuthResponse(token, user.getId(), actorId, user.getEmail(), user.getRole(), user.getFullName());
    }

    private UUID createRoleActor(UserEntity user, AuthDtos.RegisterRequest req, Instant now) {
        return switch (user.getRole()) {
            case CUSTOMER -> {
                CustomerEntity c = customerRepository.save(new CustomerEntity(
                        UUID.randomUUID(), user.getId(), req.lat(), req.lng(), now));
                yield c.getId();
            }
            case RESTAURANT -> {
                double lat = req.lat() != null ? req.lat() : 12.9716;
                double lng = req.lng() != null ? req.lng() : 77.5946;
                String name = (req.restaurantName() != null && !req.restaurantName().isBlank())
                        ? req.restaurantName().trim() : user.getFullName();
                RestaurantEntity r = restaurantRepository.save(new RestaurantEntity(
                        UUID.randomUUID(), user.getId(), name, lat, lng, now));
                yield r.getId();
            }
            case RIDER -> {
                int cap = req.capacity() != null ? req.capacity() : 2;
                boolean online = req.lat() != null && req.lng() != null;
                RiderEntity rider = riderRepository.save(new RiderEntity(
                        UUID.randomUUID(), user.getId(), cap, online,
                        req.lat(), req.lng(), online ? now : null, now));
                yield rider.getId();
            }
            case ADMIN -> user.getId();
        };
    }

    @Transactional(readOnly = true)
    public AuthDtos.AuthResponse login(AuthDtos.LoginRequest req) {
        String normalizedEmail = req.email().trim().toLowerCase(Locale.ROOT);
        UserEntity user = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password"));
        if (!passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }
        UUID actorId = resolveActorId(user);
        String token = jwtService.issueToken(user.getId(), user.getEmail(), user.getRole(), actorId);
        return new AuthDtos.AuthResponse(token, user.getId(), actorId, user.getEmail(), user.getRole(), user.getFullName());
    }

    private UUID resolveActorId(UserEntity user) {
        return switch (user.getRole()) {
            case CUSTOMER -> customerRepository.findByUserId(user.getId()).map(CustomerEntity::getId).orElse(null);
            case RESTAURANT -> restaurantRepository.findByUserId(user.getId()).map(RestaurantEntity::getId).orElse(null);
            case RIDER -> riderRepository.findByUserId(user.getId()).map(RiderEntity::getId).orElse(null);
            case ADMIN -> user.getId();
        };
    }
}
