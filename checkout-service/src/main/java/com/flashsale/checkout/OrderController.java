package com.flashsale.checkout;

import com.flashsale.checkout.Orders.Order;
import com.flashsale.checkout.Orders.Status;
import com.flashsale.common.ApiException;
import com.flashsale.common.ValidId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OrderController {

    record CheckoutRequest(@ValidId String reservationId) {
    }

    record OrderResponse(UUID id, Status status, UUID reservationId) {
        static OrderResponse of(Order order) {
            return new OrderResponse(order.id(), order.status(), order.reservationId());
        }
    }

    private final Checkout checkout;
    private final CheckoutLimit limit;
    private final Orders orders;

    OrderController(Checkout checkout, CheckoutLimit limit, Orders orders) {
        this.checkout = checkout;
        this.limit = limit;
        this.orders = orders;
    }

    @PostMapping("/api/checkout")
    @ResponseStatus(HttpStatus.CREATED)
    OrderResponse checkout(@AuthenticationPrincipal Jwt user,
                           @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 200) String idempotencyKey,
                           @Valid @RequestBody CheckoutRequest request) {
        var reservation = uuid(request.reservationId()).orElseThrow(() -> ApiException.notFound("Reservation"));
        return OrderResponse.of(limit.run(() ->
                checkout.start(user.getSubject(), user.getTokenValue(), idempotencyKey, reservation)));
    }

    @GetMapping("/api/orders/{orderId}")
    OrderResponse order(@AuthenticationPrincipal Jwt user, @PathVariable String orderId) {
        return uuid(orderId).flatMap(id -> orders.find(id, user.getSubject())).map(OrderResponse::of)
                .orElseThrow(() -> ApiException.notFound("Order"));
    }

    /** All our IDs are UUIDs, so anything else cannot exist. */
    static Optional<UUID> uuid(String text) {
        try {
            return Optional.of(UUID.fromString(text));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
