package com.tomato.tracking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryTrackingBroadcaster implements TrackingBroadcaster {
    private static final Logger log = LoggerFactory.getLogger(InMemoryTrackingBroadcaster.class);
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L; // 30 minutes

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();

    @Override
    public SseEmitter register(UUID orderId, TrackingEventPayload initialSnapshot) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emittersByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());

        try {
            emitter.send(SseEmitter.event()
                    .name(initialSnapshot.eventType())
                    .data(initialSnapshot));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    @Override
    public void publish(UUID orderId, TrackingEventPayload payload, boolean completeStream) {
        List<SseEmitter> list = emittersByOrder.get(orderId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event()
                        .name(payload.eventType())
                        .data(payload));
                if (completeStream) {
                    emitter.complete();
                    removeEmitter(orderId, emitter);
                }
            } catch (Exception ex) {
                log.debug("Dropping dead SSE subscriber for order {}: {}", orderId, ex.getMessage());
                removeEmitter(orderId, emitter);
            }
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        emittersByOrder.forEach((orderId, list) -> {
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (Exception ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByOrder.remove(orderId, list);
            }
        }
    }
}
