package com.flashsale.inventory;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Explained in application.yml. */
@ConfigurationProperties("flashsale.reservations")
record ReservationProperties(Duration ttl, Duration paymentHold, int maxBatch, int maxWaiting, int maxConcurrentBatches,
                             Duration expiryInterval) {
}
