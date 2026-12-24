package com.flashsale.checkout;

import com.flashsale.common.ApiException;
import com.flashsale.common.ValidId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OrderController {

    record CheckoutRequest(@ValidId String reservationId) {
    }

    @PostMapping("/api/checkout")
    void checkout(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 200) String idempotencyKey,
                  @Valid @RequestBody CheckoutRequest request) {
        throw ApiException.notBuiltYet("checkout", 4);
    }

    @GetMapping("/api/orders/{orderId}")
    void order(@PathVariable String orderId) {
        // Nothing can create an order before phase 4, so no ID exists.
        throw ApiException.notFound("Order");
    }
}
