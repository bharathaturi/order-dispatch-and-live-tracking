package com.tomato.order;

import com.tomato.actor.RiderEntity;
import com.tomato.common.GeoUtils;
import com.tomato.config.AppProperties;
import org.springframework.stereotype.Component;

@Component
public class EtaCalculator {
    private final AppProperties properties;

    public EtaCalculator(AppProperties properties) {
        this.properties = properties;
    }

    public Long estimateEtaSeconds(OrderEntity order, RiderEntity rider) {
        if (order.getStatus().isTerminal()) {
            return 0L;
        }
        double speedKmh = properties.eta().averageSpeedKmh();
        long pickupBuffer = properties.eta().pickupBufferSeconds();

        return switch (order.getStatus()) {
            case PLACED, ACCEPTED -> {
                double leg = GeoUtils.haversineMeters(
                        order.getPickupLat(), order.getPickupLng(),
                        order.getDropoffLat(), order.getDropoffLng());
                long prepRemain = order.getStatus() == OrderStatus.PLACED ? 900L : 600L;
                yield prepRemain + pickupBuffer + GeoUtils.estimateTravelSeconds(leg, speedKmh);
            }
            case READY -> {
                double leg2 = GeoUtils.haversineMeters(
                        order.getPickupLat(), order.getPickupLng(),
                        order.getDropoffLat(), order.getDropoffLng());
                if (rider != null && rider.getLastLat() != null && rider.getLastLng() != null) {
                    double leg1 = GeoUtils.haversineMeters(
                            rider.getLastLat(), rider.getLastLng(),
                            order.getPickupLat(), order.getPickupLng());
                    yield GeoUtils.estimateTravelSeconds(leg1, speedKmh)
                            + pickupBuffer
                            + GeoUtils.estimateTravelSeconds(leg2, speedKmh);
                }
                yield 300L + pickupBuffer + GeoUtils.estimateTravelSeconds(leg2, speedKmh);
            }
            case PICKED_UP -> {
                if (rider != null && rider.getLastLat() != null && rider.getLastLng() != null) {
                    double remain = GeoUtils.haversineMeters(
                            rider.getLastLat(), rider.getLastLng(),
                            order.getDropoffLat(), order.getDropoffLng());
                    yield GeoUtils.estimateTravelSeconds(remain, speedKmh);
                }
                double leg = GeoUtils.haversineMeters(
                        order.getPickupLat(), order.getPickupLng(),
                        order.getDropoffLat(), order.getDropoffLng());
                yield GeoUtils.estimateTravelSeconds(leg, speedKmh);
            }
            case DELIVERED, CANCELLED -> 0L;
        };
    }

    public Double distanceToTargetMeters(OrderEntity order, RiderEntity rider) {
        if (rider == null || rider.getLastLat() == null || rider.getLastLng() == null) {
            return null;
        }
        return switch (order.getStatus()) {
            case READY -> GeoUtils.haversineMeters(
                    rider.getLastLat(), rider.getLastLng(),
                    order.getPickupLat(), order.getPickupLng());
            case PICKED_UP -> GeoUtils.haversineMeters(
                    rider.getLastLat(), rider.getLastLng(),
                    order.getDropoffLat(), order.getDropoffLng());
            default -> null;
        };
    }
}
