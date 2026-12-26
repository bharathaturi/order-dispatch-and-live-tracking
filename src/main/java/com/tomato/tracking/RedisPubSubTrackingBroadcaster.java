package com.tomato.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Multi-instance SSE broadcaster backed by Redis Pub/Sub (enabled when REDIS_ENABLED=true).
 */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class RedisPubSubTrackingBroadcaster implements TrackingBroadcaster, MessageListener {
    private static final Logger log = LoggerFactory.getLogger(RedisPubSubTrackingBroadcaster.class);
    private static final String CHANNEL_PREFIX = "tomato:tracking:";
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L;

    private record Envelope(TrackingEventPayload payload, boolean completeStream) {}

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final StringRedisTemplate redisTemplate;
    private final RedisMessageListenerContainer listenerContainer;
    private final ObjectMapper objectMapper;

    public RedisPubSubTrackingBroadcaster(StringRedisTemplate redisTemplate,
                                          RedisMessageListenerContainer listenerContainer,
                                          ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.listenerContainer = listenerContainer;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void subscribe() {
        listenerContainer.addMessageListener(this, new PatternTopic(CHANNEL_PREFIX + "*"));
    }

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
        try {
            String json = objectMapper.writeValueAsString(new Envelope(payload, completeStream));
            redisTemplate.convertAndSend(CHANNEL_PREFIX + orderId, json);
        } catch (Exception ex) {
            log.warn("Redis publish failed for order {}, delivering locally: {}", orderId, ex.getMessage());
            deliverLocally(orderId, payload, completeStream);
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
            UUID orderId = UUID.fromString(channel.substring(CHANNEL_PREFIX.length()));
            Envelope env = objectMapper.readValue(message.getBody(), Envelope.class);
            deliverLocally(orderId, env.payload(), env.completeStream());
        } catch (Exception ex) {
            log.warn("Failed to process Redis tracking message: {}", ex.getMessage());
        }
    }

    private void deliverLocally(UUID orderId, TrackingEventPayload payload, boolean completeStream) {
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
