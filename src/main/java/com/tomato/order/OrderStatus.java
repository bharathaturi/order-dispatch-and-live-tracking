package com.tomato.order;

import com.tomato.auth.Role;
import com.tomato.common.ApiException;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(OrderStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(PLACED, EnumSet.of(ACCEPTED, CANCELLED));
        ALLOWED_TRANSITIONS.put(ACCEPTED, EnumSet.of(READY, CANCELLED));
        ALLOWED_TRANSITIONS.put(READY, EnumSet.of(PICKED_UP, CANCELLED));
        ALLOWED_TRANSITIONS.put(PICKED_UP, EnumSet.of(DELIVERED, CANCELLED));
        ALLOWED_TRANSITIONS.put(DELIVERED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED_TRANSITIONS.put(CANCELLED, EnumSet.noneOf(OrderStatus.class));
    }

    public boolean isTerminal() {
        return this == DELIVERED || this == CANCELLED;
    }

    public boolean canTransitionTo(OrderStatus target) {
        return ALLOWED_TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public void validateTransition(OrderStatus target, Role actorRole) {
        if (!canTransitionTo(target)) {
            throw ApiException.conflict(
                    "INVALID_STATUS_TRANSITION",
                    "Cannot transition order from " + this + " to " + target
            );
        }
        if (actorRole == Role.ADMIN) {
            return;
        }
        boolean allowed = switch (target) {
            case ACCEPTED, READY -> actorRole == Role.RESTAURANT;
            case PICKED_UP, DELIVERED -> actorRole == Role.RIDER;
            case CANCELLED -> switch (this) {
                case PLACED -> actorRole == Role.CUSTOMER || actorRole == Role.RESTAURANT;
                case ACCEPTED, READY -> actorRole == Role.RESTAURANT;
                default -> false;
            };
            case PLACED -> false;
        };
        if (!allowed) {
            throw ApiException.forbidden(
                    "ROLE_NOT_ALLOWED_FOR_TRANSITION",
                    "Role " + actorRole + " cannot transition order from " + this + " to " + target
            );
        }
    }
}
