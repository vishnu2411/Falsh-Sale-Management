package com.flashsale.checkout;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drives orders forward: starts them, asks for payment, and finishes what a crash or a silent provider left open. */
@Component
class Checkout {

    private static final Logger log = LoggerFactory.getLogger(Checkout.class);

    /** How long the request that created an order gets to ask for its payment, before the background job does. */
    private static final Duration REQUEST_GRACE = Duration.ofSeconds(5);

    private final Orders orders;
    private final OrderTable table;
    private final InventoryClient inventory;
    private final PaymentProvider payments;
    private final PaymentProperties properties;

    Checkout(Orders orders, OrderTable table, InventoryClient inventory, PaymentProvider payments,
             PaymentProperties properties) {
        this.orders = orders;
        this.table = table;
        this.inventory = inventory;
        this.payments = payments;
        this.properties = properties;
    }

    /** Safe to repeat, with the same key or another. No database transaction is open while other systems are called. */
    Order start(String userId, String userToken, String key, UUID reservationId) {
        var known = table.findByKey(userId, key);
        if (known.isPresent()) {
            return known.get().requireReservation(reservationId);
        }
        // Asked before inventory, which no longer knows the reservation as open once it is sold.
        var existing = table.findByReservation(reservationId, userId);
        if (existing.isPresent()) {
            return orders.remember(userId, key, existing.get());
        }
        var order = orders.create(userId, key, inventory.startCheckout(reservationId, userToken));
        try {
            requestPayment(order);
        } catch (RuntimeException e) {
            // The order is saved, and finishOpenWork() asks again.
            log.warn("Could not request payment for order {} yet", order.id(), e);
        }
        return order;
    }

    private void requestPayment(Order order) {
        payments.charge(order.id(), order.correlationId());
        table.markPaymentRequested(order.id());
    }

    @Scheduled(fixedDelay = 1000)
    void finishOpenWork() {
        forEach(table.withoutPaymentRequest(REQUEST_GRACE), "request payment for", this::requestPayment);
        forEach(table.unpaidFor(properties.timeout()), "cancel", orders::timedOut);
        forEach(table.waitingForRefund(), "refund", id -> {
            // A crash between the two repeats the refund, which the provider ignores.
            payments.refund(id);
            orders.refunded(id);
        });
    }

    private <T> void forEach(Iterable<T> work, String what, Consumer<T> step) {
        for (var item : work) {
            try {
                step.accept(item);
            } catch (RuntimeException e) {
                // One order's problem must not stop the others. The next run tries it again.
                log.error("Could not {} {}", what, item, e);
            }
        }
    }
}
