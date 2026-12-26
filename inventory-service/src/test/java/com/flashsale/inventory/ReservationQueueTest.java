package com.flashsale.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.flashsale.common.ApiException;
import com.flashsale.common.ProductKey;
import com.flashsale.inventory.Reservations.Held;
import com.flashsale.inventory.Reservations.Request;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class ReservationQueueTest {

    final Reservations reservations = mock(Reservations.class);
    final ProductKey product = new ProductKey("s", "p");
    final Request one = new Request("u", 1);

    ReservationQueue queue(int maxWaiting) {
        return new ReservationQueue(reservations,
                new ReservationProperties(Duration.ofMinutes(1), Duration.ofMinutes(1), 200, maxWaiting, 4,
                        Duration.ofSeconds(1)));
    }

    @Test
    void refusesWorkWhenTooManyAreWaiting() throws Exception {
        var saving = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(reservations.reserve(any(), any())).thenAnswer(call -> {
            saving.countDown();
            finish.await();
            return List.of(Optional.of(new Held(UUID.randomUUID(), Instant.now())));
        });
        var queue = queue(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> queue.reserve(product, one));
            saving.await();

            assertThatThrownBy(() -> queue.reserve(product, one)).isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).status().value()).isEqualTo(429);

            finish.countDown();
            assertThat(first.get()).isPresent();
        }
        assertThat(queue.reserve(product, one)).isPresent();
    }

    @Test
    void aFailedGroupFailsItsCallersAndTheNextOneStillWorks() {
        when(reservations.reserve(any(), any()))
                .thenThrow(new IllegalStateException("database down"))
                .thenReturn(List.of(Optional.empty()));
        var queue = queue(10);

        assertThatThrownBy(() -> queue.reserve(product, one)).hasMessage("database down");
        assertThat(queue.reserve(product, one)).isEmpty();
    }
}
