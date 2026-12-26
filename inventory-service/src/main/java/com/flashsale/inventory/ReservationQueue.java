package com.flashsale.inventory;

import com.flashsale.common.BusyException;
import com.flashsale.common.ProductKey;
import com.flashsale.inventory.Reservations.Held;
import com.flashsale.inventory.Reservations.Request;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Groups simultaneous requests for the same product, so that a popular product costs one transaction per group and not
 * one per buyer. Each product has at most one group being saved, so a popular product uses one connection and cannot
 * starve the others.
 *
 * <p>This is only for speed. It decides nothing about stock, and several instances can run side by side.
 */
@Component
class ReservationQueue implements MeterBinder {

    private record Waiting(Request request, CompletableFuture<Optional<Held>> result) {
    }

    private static class Line {
        final Queue<Waiting> entries = new ArrayDeque<>();
        // The queue itself may only be touched inside compute(). Anyone may read this.
        volatile int length;
    }

    private final Reservations reservations;
    private final ReservationProperties properties;
    private final Semaphore batches;
    private final AtomicInteger waiting = new AtomicInteger();
    // A product is present exactly while one thread is working through its queue. Every change goes through
    // compute(), which is atomic per product, so a request can never join a queue that its thread has just left.
    private final ConcurrentHashMap<ProductKey, Line> lines = new ConcurrentHashMap<>();

    ReservationQueue(Reservations reservations, ReservationProperties properties) {
        this.reservations = reservations;
        this.properties = properties;
        this.batches = new Semaphore(properties.maxConcurrentBatches(), true);
    }

    @Override
    public void bindTo(MeterRegistry meters) {
        meters.gauge("flashsale.reserve.waiting", waiting);
    }

    /** How many requests for a product are waiting. */
    int crowd(ProductKey product) {
        var line = lines.get(product);
        return line == null ? 0 : line.length;
    }

    /** Waits until the reservation is saved or refused. Empty means sold out. */
    Optional<Held> reserve(ProductKey product, Request request) {
        if (waiting.incrementAndGet() > properties.maxWaiting()) {
            waiting.decrementAndGet();
            throw BusyException.overloaded();
        }
        try {
            var entry = new Waiting(request, new CompletableFuture<>());
            lines.compute(product, (key, line) -> {
                if (line == null) {
                    line = new Line();
                    Thread.startVirtualThread(() -> work(product));
                }
                line.entries.add(entry);
                line.length = line.entries.size();
                return line;
            });
            return entry.result().join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        } finally {
            waiting.decrementAndGet();
        }
    }

    private void work(ProductKey product) {
        while (true) {
            batches.acquireUninterruptibly();
            try {
                var group = nextGroup(product);
                if (group.isEmpty()) {
                    return;
                }
                save(product, group);
            } finally {
                batches.release();
            }
        }
    }

    private List<Waiting> nextGroup(ProductKey product) {
        var group = new ArrayList<Waiting>();
        lines.compute(product, (key, line) -> {
            while (!line.entries.isEmpty() && group.size() < properties.maxBatch()) {
                group.add(line.entries.remove());
            }
            line.length = line.entries.size();
            // Returning null removes the entry, so the next request starts a new thread.
            return group.isEmpty() ? null : line;
        });
        return group;
    }

    private void save(ProductKey product, List<Waiting> group) {
        try {
            var results = reservations.reserve(product, group.stream().map(Waiting::request).toList());
            for (int i = 0; i < group.size(); i++) {
                group.get(i).result().complete(results.get(i));
            }
        } catch (Throwable e) {
            // The transaction rolled back, so nobody in the group has a reservation.
            group.forEach(entry -> entry.result().completeExceptionally(e));
        }
    }
}
