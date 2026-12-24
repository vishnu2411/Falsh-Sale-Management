package com.flashsale.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flashsale.common.BusyException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class CheckoutLimitTest {

    final CheckoutLimit limit = new CheckoutLimit(new CheckoutLimit.Settings(1, Duration.ofMillis(50)));

    @Test
    void refusesWhoeverWaitsTooLong() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> limit.run(() -> {
                started.countDown();
                try {
                    finish.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return "done";
            }));
            started.await();

            assertThatThrownBy(() -> limit.run(() -> "never")).isInstanceOf(BusyException.class);

            finish.countDown();
            assertThat(first.get()).isEqualTo("done");
        }
        assertThat(limit.run(() -> "next")).isEqualTo("next");
    }

    @Test
    void aFailureGivesItsPlaceBack() {
        assertThatThrownBy(() -> limit.run(() -> {
            throw new IllegalStateException("broken");
        })).hasMessage("broken");

        assertThat(limit.run(() -> "next")).isEqualTo("next");
    }
}
