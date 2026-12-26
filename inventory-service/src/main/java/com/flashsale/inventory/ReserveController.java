package com.flashsale.inventory;

import com.flashsale.common.ApiException;
import com.flashsale.common.ProductKey;
import com.flashsale.common.ValidId;
import com.flashsale.inventory.Reservations.Request;
import io.micrometer.core.instrument.Metrics;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ReserveController {

    private static final Logger log = LoggerFactory.getLogger(ReserveController.class);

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
        var held = queue.reserve(product, new Request(user.getSubject(), request.qty()))
                .orElseThrow(ReserveController::notEnough);
        Metrics.counter("flashsale.reservations", "result", "held").increment();
        // There are never more of these than units, so logging each one is affordable even in a spike.
        log.info("Reserved {} of {} for user {} as reservation {}", request.qty(), product.eventKey(),
                user.getSubject(), held.id());
        return new ReserveResponse(held.id(), held.expiresAt());
    }

    private static ApiException notEnough() {
        Metrics.counter("flashsale.reservations", "result", "sold_out").increment();
        return new ApiException(HttpStatus.CONFLICT, "sold_out", "Not enough stock left");
    }
}
