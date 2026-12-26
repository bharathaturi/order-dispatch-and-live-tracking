package com.tomato.auth;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public final class AuthDtos {
    private AuthDtos() {}

    public record RegisterRequest(
            @NotBlank @Email String email,
            @NotBlank @Size(min = 6, max = 128) String password,
            @NotBlank @JsonProperty("full_name") @JsonAlias("fullName") String fullName,
            @NotNull Role role,
            @Min(1) @Max(20) Integer capacity,
            @JsonProperty("restaurant_name") @JsonAlias("restaurantName") String restaurantName,
            Double lat,
            Double lng
    ) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password
    ) {}

    public record AuthResponse(
            String token,
            @JsonProperty("user_id") UUID userId,
            @JsonProperty("actor_id") UUID actorId,
            String email,
            Role role,
            @JsonProperty("full_name") String fullName
    ) {}

    public record MeResponse(
            @JsonProperty("user_id") UUID userId,
            @JsonProperty("actor_id") UUID actorId,
            String email,
            Role role
    ) {}
}
