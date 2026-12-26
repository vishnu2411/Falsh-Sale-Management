package com.flashsale.checkout;

import com.flashsale.common.ApiException;
import com.flashsale.common.ProductKey;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/** @param cancelReason null unless the order was cancelled or refunded */
record Order(UUID id, UUID reservationId, String userId, String storeId, String productId, int qty, OrderStatus status,
             String cancelReason, String correlationId) {

    ProductKey product() {
        return new ProductKey(storeId, productId);
    }

    /** An Idempotency-Key always stands for the same request, and so for the same reservation. */
    Order requireReservation(UUID expected) {
        if (!reservationId.equals(expected)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency_key_reused",
                    "This Idempotency-Key was already used with a different body");
        }
        return this;
    }
}
