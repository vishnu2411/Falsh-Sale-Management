package com.flashsale.checkout;

import java.util.UUID;

/** What checkout needs from a payment provider. Both calls can be repeated safely. Results arrive by webhook. */
interface PaymentProvider {

    void charge(UUID orderId, String correlationId);

    void refund(UUID orderId);
}
