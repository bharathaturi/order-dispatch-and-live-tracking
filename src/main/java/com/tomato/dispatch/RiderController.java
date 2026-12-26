package com.tomato.dispatch;

import com.tomato.actor.RiderEntity;
import com.tomato.actor.RiderRepository;
import com.tomato.auth.Role;
import com.tomato.auth.UserPrincipal;
import com.tomato.common.ApiException;
import com.tomato.location.RiderLocationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders & Dispatch", description = "High-frequency rider location pings, active offers, and race-safe offer acceptance")
public class RiderController {
    private final RiderLocationService locationService;
    private final DispatchService dispatchService;
    private final RiderRepository riderRepository;

    public RiderController(RiderLocationService locationService,
                           DispatchService dispatchService,
                           RiderRepository riderRepository) {
        this.locationService = locationService;
        this.dispatchService = dispatchService;
        this.riderRepository = riderRepository;
    }

    public record RiderProfileResponse(
            UUID id,
            int capacity,
            int activeLoad,
            boolean online,
            Double lat,
            Double lng,
            Instant lastSeenAt
    ) {}

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "List all riders with live location, online status, and load (ADMIN only)")
    public List<RiderProfileResponse> listRiders() {
        return riderRepository.findAll().stream()
                .map(r -> new RiderProfileResponse(r.getId(), r.getCapacity(), r.getActiveLoad(), r.isOnline(),
                        r.getLastLat(), r.getLastLng(), r.getLastSeenAt()))
                .toList();
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get rider status, capacity, active load, and online state")
    public RiderProfileResponse getRider(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id
    ) {
        if (principal.role() != Role.ADMIN && !(principal.role() == Role.RIDER && id.equals(principal.actorId()))) {
            throw ApiException.forbidden("FORBIDDEN", "Access denied to rider profile");
        }
        RiderEntity r = riderRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found: " + id));
        return new RiderProfileResponse(r.getId(), r.getCapacity(), r.getActiveLoad(), r.isOnline(),
                r.getLastLat(), r.getLastLng(), r.getLastSeenAt());
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest rider GPS ping (every ~5s); marks rider online and updates live tracking ETA")
    public RiderLocationService.LocationUpdateResponse updateLocation(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id,
            @Valid @RequestBody RiderLocationService.LocationUpdateRequest request
    ) {
        return locationService.updateLocation(principal, id, request);
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List active pending dispatch offers for a rider")
    public DispatchDtos.OfferListResponse getOffers(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id
    ) {
        return dispatchService.getActiveOffers(principal, id);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept a pending dispatch offer (race-safe: single rider per order, enforces capacity)")
    public DispatchDtos.AcceptOfferResponse acceptOffer(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id,
            @PathVariable UUID offerId
    ) {
        return dispatchService.acceptOffer(principal, id, offerId);
    }

    @PostMapping("/{id}/offers/{offerId}/decline")
    @Operation(summary = "Decline a pending dispatch offer and immediately trigger dispatch to next nearest rider")
    public DispatchDtos.DeclineOfferResponse declineOffer(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id,
            @PathVariable UUID offerId
    ) {
        return dispatchService.declineOffer(principal, id, offerId);
    }
}
