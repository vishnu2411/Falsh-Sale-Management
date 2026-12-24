package com.flashsale.checkout;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param webhookSecret    shared with the payment provider
 * @param webhookTolerance how far a webhook's timestamp may be from our clock. Limits how long a captured
 *                         request can be sent again
 */
@ConfigurationProperties("flashsale.payments")
record PaymentProperties(String webhookSecret, Duration webhookTolerance) {

    PaymentProperties {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            throw new IllegalArgumentException("PAYMENT_WEBHOOK_SECRET must be set");
        }
    }
}
