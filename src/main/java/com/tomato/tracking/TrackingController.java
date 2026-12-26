package com.tomato.tracking;

import com.tomato.auth.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Live Tracking", description = "Server-Sent Events (SSE) stream for live order status, rider coordinates, and ETA")
public class TrackingController {
    private final TrackingService trackingService;

    public TrackingController(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to real-time SSE tracking events (snapshot, status, assignment, location with live ETA). Supports Bearer header or ?token=<jwt>.")
    public SseEmitter trackOrder(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id,
            @Parameter(description = "Optional JWT query parameter for browser EventSource clients")
            @RequestParam(value = "token", required = false) String token,
            HttpServletResponse response
    ) {
        // Prevent reverse proxies (Nginx, Render, Cloudflare) from buffering live SSE frames
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        return trackingService.subscribe(principal, id);
    }
}
