package com.tomato.auth;

import java.util.UUID;

public record UserPrincipal(
        UUID userId,
        String email,
        Role role,
        UUID actorId
) {}
