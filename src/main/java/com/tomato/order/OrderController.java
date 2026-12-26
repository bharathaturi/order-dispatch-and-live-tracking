package com.tomato.order;

import com.tomato.auth.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Idempotent order creation, state machine transitions, and order retrieval")
public class OrderController {
    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Create an order (idempotent via Idempotency-Key header)")
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @AuthenticationPrincipal UserPrincipal principal,
            @Parameter(description = "Unique idempotency key for safe retries", required = true)
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest request
    ) {
        OrderService.CreateOrderResult result = orderService.createOrder(principal, idempotencyKey, request);
        if (result.replayed()) {
            return ResponseEntity.ok()
                    .header("Idempotent-Replayed", "true")
                    .body(result.order());
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(result.order());
    }

    @GetMapping
    @Operation(summary = "List orders visible to the authenticated actor")
    public List<OrderDtos.OrderResponse> listOrders(@AuthenticationPrincipal UserPrincipal principal) {
        return orderService.listOrders(principal);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get order details, live rider summary, ETA, and status history")
    public OrderDtos.OrderResponse getOrder(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id
    ) {
        return orderService.getOrder(principal, id);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order status according to the state machine and actor role")
    public OrderDtos.OrderResponse updateStatus(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id,
            @Valid @RequestBody OrderDtos.UpdateOrderStatusRequest request
    ) {
        return orderService.updateStatus(principal, id, request);
    }
}
