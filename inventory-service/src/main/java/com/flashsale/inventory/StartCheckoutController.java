package com.flashsale.inventory;

import com.flashsale.common.ApiException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * For the checkout service, not for the public: the edge does not let /internal through. Checkout passes on the
 * user's own token, so nobody can check out someone else's reservation.
 */
@RestController
class StartCheckoutController {

    private final Reservations reservations;

    StartCheckoutController(Reservations reservations) {
        this.reservations = reservations;
    }

    @PostMapping("/internal/reservations/{id}/checkout")
    Reservations.Details start(@AuthenticationPrincipal Jwt user, @PathVariable UUID id) {
        return reservations.startCheckout(id, user.getSubject()).orElseThrow(() ->
                new ApiException(HttpStatus.CONFLICT, "reservation_ended",
                        "The reservation has expired or was released"));
    }
}
