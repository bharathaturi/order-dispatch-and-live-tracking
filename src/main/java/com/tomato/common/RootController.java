package com.tomato.common;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class RootController {

    @GetMapping("/")
    public Map<String, Object> root() {
        return Map.of(
                "service", "tomato-dispatch-backend",
                "status", "UP",
                "docs", "/docs",
                "openapi", "/v3/api-docs",
                "health", "/actuator/health"
        );
    }
}
