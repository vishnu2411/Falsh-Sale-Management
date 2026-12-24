package com.flashsale.inventory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Puts abandoned stock back on sale. Several instances may run at once, because each product is locked in turn. */
@Component
class ReservationExpiry {

    // Small, so that buyers of a popular product do not wait long behind one sweep.
    private static final int LIMIT = 100;
    private static final Logger log = LoggerFactory.getLogger(ReservationExpiry.class);

    private final Reservations reservations;

    ReservationExpiry(Reservations reservations) {
        this.reservations = reservations;
    }

    @Scheduled(fixedDelayString = "${flashsale.reservations.expiry-interval}")
    void sweep() {
        for (var product : reservations.productsWithExpired()) {
            try {
                int total = 0;
                int count;
                do {
                    count = reservations.expire(product, LIMIT);
                    total += count;
                } while (count == LIMIT);
                log.info("Expired {} reservations of {}", total, product.eventKey());
            } catch (RuntimeException e) {
                // One product's problem must not keep the others' stock locked away. The next sweep tries again.
                log.error("Could not expire reservations of {}", product.eventKey(), e);
            }
        }
    }
}
