package com.tomato.payment;

import com.tomato.common.ApiException;
import com.tomato.config.AppProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Verifies X-Signature header in format:
 *   t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 * Uses constant-time byte comparison and replay window enforcement.
 */
@Component
public class PaymentSignatureVerifier {
    private static final String HMAC_ALG = "HmacSHA256";
    private final String secret;
    private final long toleranceSeconds;

    public PaymentSignatureVerifier(AppProperties properties) {
        this.secret = properties.payments().webhookSecret();
        this.toleranceSeconds = properties.payments().webhookToleranceSeconds();
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET must be configured");
        }
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw ApiException.unauthorized("MISSING_SIGNATURE", "Missing X-Signature header");
        }

        String timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq == trimmed.length() - 1) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                timestamp = value;
            } else if ("v1".equals(key)) {
                signatures.add(value.toLowerCase(Locale.ROOT));
            }
        }

        if (timestamp == null || signatures.isEmpty()) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_FORMAT",
                    "X-Signature must contain t=<unix_seconds>,v1=<hex_hmac_sha256>");
        }

        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_TIMESTAMP", "Signature timestamp must be unix seconds");
        }

        long nowEpoch = Instant.now().getEpochSecond();
        if (ts <= 0) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_TIMESTAMP", "Signature timestamp must be positive unix seconds");
        }
        long diff = nowEpoch >= ts ? (nowEpoch - ts) : (ts - nowEpoch);
        if (toleranceSeconds > 0 && diff > toleranceSeconds) {
            throw ApiException.unauthorized("SIGNATURE_EXPIRED",
                    "Webhook signature timestamp is outside the allowed tolerance window");
        }

        String expectedHex = computeHmacHex(secret, timestamp, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);

        boolean matched = false;
        for (String candidate : signatures) {
            if (MessageDigest.isEqual(expectedBytes, candidate.getBytes(StandardCharsets.UTF_8))) {
                matched = true;
                break;
            }
        }
        if (!matched) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook HMAC signature verification failed");
        }
    }

    public static String computeHmacHex(String secret, String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
            mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            byte[] digest = mac.doFinal(rawBody);
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }
}
