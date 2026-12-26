package com.tomato.actor;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/restaurants")
@Tag(name = "Restaurants", description = "Restaurant directory for customer ordering and ops maps")
public class RestaurantController {
    private final RestaurantRepository restaurantRepository;

    public RestaurantController(RestaurantRepository restaurantRepository) {
        this.restaurantRepository = restaurantRepository;
    }

    public record RestaurantResponse(UUID id, String name, double lat, double lng) {}

    @GetMapping
    @Operation(summary = "List all restaurants with coordinates")
    public List<RestaurantResponse> listRestaurants() {
        return restaurantRepository.findAll().stream()
                .map(r -> new RestaurantResponse(r.getId(), r.getName(), r.getLat(), r.getLng()))
                .toList();
    }
}
