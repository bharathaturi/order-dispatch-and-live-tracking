package com.tomato.support;

import com.tomato.actor.RiderEntity;
import com.tomato.config.AppProperties;
import com.tomato.dispatch.DispatchOfferEntity;
import com.tomato.dispatch.DispatchOfferStatus;
import com.tomato.order.OrderEntity;
import com.tomato.order.OrderStatus;
import com.tomato.order.PaymentStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Component
public class DelayClassifier {
    private final AppProperties properties;

    public DelayClassifier(AppProperties properties) {
        this.properties = properties;
    }

    public record DelayClassification(
            DelayReason reason,
            String severity,
            String explanation,
            List<String> evidence
    ) {}

    public DelayClassification classify(OrderEntity order,
                                        RiderEntity rider,
                                        List<DispatchOfferEntity> offers,
                                        Instant now) {
        List<String> evidence = new ArrayList<>();
        long expiredOffers = offers.stream().filter(o -> o.getStatus() == DispatchOfferStatus.EXPIRED).count();
        long declinedOffers = offers.stream().filter(o -> o.getStatus() == DispatchOfferStatus.DECLINED).count();

        if (order.getStatus() == OrderStatus.CANCELLED) {
            evidence.add("order_status=CANCELLED");
            if (order.getCancellationReason() != null) {
                evidence.add("cancellation_reason=" + order.getCancellationReason());
            }
            return new DelayClassification(
                    DelayReason.ORDER_CANCELLED,
                    "HIGH",
                    "The order was cancelled" + (order.getCancellationReason() != null ? ": " + order.getCancellationReason() : "."),
                    evidence
            );
        }

        if (order.getStatus() == OrderStatus.DELIVERED) {
            evidence.add("order_status=DELIVERED");
            return new DelayClassification(DelayReason.NONE, "NONE", "The order has already been delivered.", evidence);
        }

        if (order.getStatus() == OrderStatus.PLACED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            long waitMin = Duration.between(order.getCreatedAt(), now).toMinutes();
            evidence.add("payment_status=" + order.getPaymentStatus());
            evidence.add("waiting_minutes=" + waitMin);
            return new DelayClassification(
                    DelayReason.PAYMENT_PENDING,
                    waitMin >= 5 ? "HIGH" : "MEDIUM",
                    "The order is still in PLACED because payment has not succeeded yet (payment_status=" + order.getPaymentStatus() + ").",
                    evidence
            );
        }

        if (order.getStatus() == OrderStatus.ACCEPTED && order.getAcceptedAt() != null) {
            long prepMin = Duration.between(order.getAcceptedAt(), now).toMinutes();
            int slaMin = properties.ai().prepSlaMinutes();
            evidence.add("prep_elapsed_minutes=" + prepMin);
            evidence.add("prep_sla_minutes=" + slaMin);
            if (prepMin > slaMin) {
                return new DelayClassification(
                        DelayReason.RESTAURANT_PREP_DELAY,
                        prepMin > slaMin + 10 ? "HIGH" : "MEDIUM",
                        "The restaurant has been preparing this order for " + prepMin + " minutes, exceeding the " + slaMin + "-minute SLA.",
                        evidence
                );
            }
            return new DelayClassification(
                    DelayReason.NONE,
                    "NONE",
                    "The restaurant is preparing the order within the expected " + slaMin + "-minute window (" + prepMin + " min elapsed).",
                    evidence
            );
        }

        if (order.getStatus() == OrderStatus.READY && order.getAssignedRiderId() == null) {
            long readyWaitSec = order.getReadyAt() != null ? Duration.between(order.getReadyAt(), now).toSeconds() : 0;
            evidence.add("ready_wait_seconds=" + readyWaitSec);
            evidence.add("offers_sent=" + offers.size());
            evidence.add("offers_expired=" + expiredOffers);
            evidence.add("offers_declined=" + declinedOffers);
            if (expiredOffers > 0) {
                return new DelayClassification(
                        DelayReason.DISPATCH_OFFER_TIMEOUT,
                        "HIGH",
                        expiredOffers + " rider offer(s) timed out before acceptance while searching for the next nearest rider.",
                        evidence
                );
            }
            if (offers.isEmpty() || declinedOffers == offers.size() || "NO_RIDER_AVAILABLE".equals(order.getDelayReason())) {
                return new DelayClassification(
                        DelayReason.NO_RIDER_AVAILABLE,
                        "HIGH",
                        "The food is ready, but no eligible rider with spare capacity is currently available inside the dispatch radius.",
                        evidence
                );
            }
            return new DelayClassification(
                    DelayReason.NONE,
                    "LOW",
                    "The order is ready and actively offered to a nearby rider for acceptance.",
                    evidence
            );
        }

        // Assigned rider checks (READY with rider, or PICKED_UP)
        if (rider != null) {
            long silentSec = rider.getLastSeenAt() != null
                    ? Duration.between(rider.getLastSeenAt(), now).toSeconds()
                    : Long.MAX_VALUE;
            evidence.add("rider_online=" + rider.isOnline());
            evidence.add("rider_silent_seconds=" + silentSec);
            if (!rider.isOnline() || silentSec > properties.dispatch().riderOfflineSeconds()) {
                return new DelayClassification(
                        DelayReason.RIDER_OFFLINE,
                        "HIGH",
                        "The assigned rider has not sent a location update for " + silentSec + " seconds and appears offline.",
                        evidence
                );
            }
        }

        if (order.getStatus() == OrderStatus.READY && order.getAssignedAt() != null) {
            long pickupMin = Duration.between(order.getAssignedAt(), now).toMinutes();
            int slaMin = properties.ai().pickupSlaMinutes();
            evidence.add("pickup_wait_minutes=" + pickupMin);
            evidence.add("pickup_sla_minutes=" + slaMin);
            if (pickupMin > slaMin) {
                return new DelayClassification(
                        DelayReason.RIDER_EN_ROUTE_TO_PICKUP_DELAY,
                        "MEDIUM",
                        "The assigned rider has taken " + pickupMin + " minutes heading to pickup (SLA: " + slaMin + " min).",
                        evidence
                );
            }
            return new DelayClassification(
                    DelayReason.NONE,
                    "NONE",
                    "A rider is assigned and on the way to the restaurant for pickup.",
                    evidence
            );
        }

        if (order.getStatus() == OrderStatus.PICKED_UP && order.getPickedUpAt() != null) {
            long transitMin = Duration.between(order.getPickedUpAt(), now).toMinutes();
            int slaMin = properties.ai().transitSlaMinutes();
            evidence.add("transit_elapsed_minutes=" + transitMin);
            evidence.add("transit_sla_minutes=" + slaMin);
            if (transitMin > slaMin) {
                return new DelayClassification(
                        DelayReason.TRANSIT_DELAY,
                        "HIGH",
                        "The order has been in transit for " + transitMin + " minutes, exceeding the " + slaMin + "-minute transit SLA.",
                        evidence
                );
            }
            return new DelayClassification(
                    DelayReason.NONE,
                    "NONE",
                    "The order has been picked up and is in transit within the expected delivery window.",
                    evidence
            );
        }

        return new DelayClassification(DelayReason.NONE, "NONE", "Order is progressing normally.", evidence);
    }
}
