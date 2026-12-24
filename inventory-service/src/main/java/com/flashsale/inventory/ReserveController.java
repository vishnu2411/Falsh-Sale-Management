package com.flashsale.inventory;

import com.flashsale.common.ApiException;
import com.flashsale.common.ValidId;
import com.flashsale.inventory.Reservations.Request;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ReserveController {

    record ReserveRequest(@ValidId String storeId, @ValidId String productId,
                          @NotNull @Min(1) @Max(1000) Integer qty) {
    }

    record ReserveResponse(UUID reservationId, Instant expiresAt) {
    }

    private final SoldOut soldOut;
    private final WaitingRoom waitingRoom;
    private final ReservationQueue queue;

    ReserveController(SoldOut soldOut, WaitingRoom waitingRoom, ReservationQueue queue) {
        this.soldOut = soldOut;
        this.waitingRoom = waitingRoom;
        this.queue = queue;
    }

    @PostMapping("/api/cart/reserve")
    @ResponseStatus(HttpStatus.CREATED)
    ReserveResponse reserve(@AuthenticationPrincipal Jwt user, @Valid @RequestBody ReserveRequest request) {
        var product = new ProductKey(request.storeId(), request.productId());
        // First, so that nobody waits in a queue for something that is gone.
        if (soldOut.test(product)) {
            throw notEnough();
        }
        waitingRoom.enter(product, user.getSubject(), queue.crowd(product));
        return queue.reserve(product, new Request(user.getSubject(), request.qty()))
                .map(it -> new ReserveResponse(it.id(), it.expiresAt()))
                .orElseThrow(ReserveController::notEnough);
    }

    private static ApiException notEnough() {
        return new ApiException(HttpStatus.CONFLICT, "sold_out", "Not enough stock left");
    }
}
