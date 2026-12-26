package com.tomato.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "HMAC-SHA256 signed payment webhook processing (idempotent)")
public class PaymentController {
    private final PaymentWebhookService webhookService;

    public PaymentController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/webhook")
    @SecurityRequirements
    @Operation(summary = "Receive signed payment webhook (payment.succeeded / payment.failed)")
    public Map<String, Object> webhook(
            @Parameter(description = "t=<unix_seconds>,v1=<hex HMAC-SHA256(secret, '<t>.<raw_body>')>", required = true)
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody byte[] rawBody
    ) {
        return webhookService.processWebhook(signature, rawBody);
    }
}
