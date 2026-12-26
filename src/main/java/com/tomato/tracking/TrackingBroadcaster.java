package com.tomato.tracking;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

public interface TrackingBroadcaster {
    SseEmitter register(UUID orderId, TrackingEventPayload initialSnapshot);
    void publish(UUID orderId, TrackingEventPayload payload, boolean completeStream);
}
