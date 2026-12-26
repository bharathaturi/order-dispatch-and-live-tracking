package com.tomato.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI tomatoOpenAPI() {
        final String schemeName = "bearerAuth";
        return new OpenAPI()
                .info(new Info()
                        .title("Tomato Order Dispatch & Live Tracking API")
                        .version("1.0.0")
                        .description("""
                                Real-time food delivery dispatch backend built with Java 21 & Spring Boot 3.
                                Features:
                                - Role-based JWT authentication (CUSTOMER, RESTAURANT, RIDER, ADMIN)
                                - Idempotent order creation with strict state machine (PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED / CANCELLED)
                                - HMAC-SHA256 signed, idempotent payment webhook gating order acceptance
                                - High-frequency rider location ingestion (PostGIS + optional Redis GEO) with 60s offline detection
                                - Async queue-driven dispatch engine (transactional outbox + FOR UPDATE SKIP LOCKED) with 30s offer timeouts and strict single-assignment & capacity locking
                                - Real-time SSE tracking stream (`GET /api/orders/{id}/track`) with live updating ETA
                                - Tool-calling AI support (`POST /api/support/ask`) grounded in live order data + ops delay classification
                                """)
                        .contact(new Contact().name("Tomato Backend Team")))
                .addSecurityItem(new SecurityRequirement().addList(schemeName))
                .components(new Components()
                        .addSecuritySchemes(schemeName, new SecurityScheme()
                                .name(schemeName)
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("JWT token obtained from /api/auth/login, /api/auth/register, or /api/eval/actors")));
    }
}
