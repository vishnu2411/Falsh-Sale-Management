package com.flashsale.checkout;

import com.flashsale.common.BusyException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Lets only so many checkouts run at once. The rest wait their turn, and after too long get 429. Without this a crowd
 * would take every database connection, and payment results would have to queue behind new orders.
 */
@Component
class CheckoutLimit implements MeterBinder {

    /** Explained in application.yml. */
    @ConfigurationProperties("flashsale.checkout")
    record Settings(int maxAtOnce, Duration maxWait) {
    }

    private final Semaphore places;
    private final Duration maxWait;

    CheckoutLimit(Settings settings) {
        // Fair, so the one who has waited longest goes first.
        this.places = new Semaphore(settings.maxAtOnce(), true);
        this.maxWait = settings.maxWait();
    }

    @Override
    public void bindTo(MeterRegistry meters) {
        meters.gauge("flashsale.checkout.waiting", places, Semaphore::getQueueLength);
    }

    <T> T run(Supplier<T> work) {
        try {
            if (!places.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS)) {
                throw BusyException.overloaded();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw BusyException.overloaded();
        }
        try {
            return work.get();
        } finally {
            places.release();
        }
    }
}
