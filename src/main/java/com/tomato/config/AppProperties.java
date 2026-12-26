package com.tomato.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Eval eval,
        Payments payments,
        Dispatch dispatch,
        Eta eta,
        Redis redis,
        Ai ai,
        Cors cors
) {
    public record Jwt(String secret, long expirationSeconds) {}
    public record Eval(boolean enabled) {}
    public record Payments(String webhookSecret, long webhookToleranceSeconds) {}
    public record Dispatch(
            boolean enabled,
            double radiusKm,
            double maxRadiusKm,
            long offerTimeoutSeconds,
            long riderOfflineSeconds,
            long pollIntervalMs,
            long expirySweepIntervalMs,
            long riderOfflineSweepIntervalMs,
            int workerThreads,
            int batchSize,
            long retryDelaySeconds,
            int maxAttempts,
            long locationHistoryMinIntervalSeconds
    ) {}
    public record Eta(double averageSpeedKmh, long pickupBufferSeconds) {}
    public record Redis(boolean enabled) {}
    public record Ai(
            boolean enabled,
            String apiKey,
            String baseUrl,
            String model,
            int timeoutSeconds,
            int prepSlaMinutes,
            int pickupSlaMinutes,
            int transitSlaMinutes
    ) {}
    public record Cors(String allowedOrigins) {}
}
