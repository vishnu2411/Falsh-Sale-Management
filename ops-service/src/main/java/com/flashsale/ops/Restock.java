package com.flashsale.ops;

import com.flashsale.ops.Sales.Speed;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/** Turns sales speed into advice: which products run out first, and how many units would last for a given time. */
@Component
class Restock {

    /** @param runsOutInMinutes 0 if it is sold out already */
    record Suggestion(String storeId, String productId, int available, int soldLastHour, double soldPerHour,
                      long runsOutInMinutes, int suggestedQuantity, String reason) {
    }

    record Suggestions(Instant generatedAt, int coverMinutes, int productsToRestock, List<Suggestion> suggestions) {
    }

    private final Sales sales;
    private final Clock clock;
    private volatile Snapshot latest = new Snapshot(Instant.EPOCH, List.of());

    private record Snapshot(Instant at, List<Speed> speeds) {
    }

    Restock(Sales sales, Clock clock) {
        this.sales = sales;
        this.clock = clock;
    }

    /**
     * @param storeId      only this store, or null for all
     * @param coverMinutes how long the stock should last at the current speed
     */
    Suggestions suggest(String storeId, int coverMinutes, int limit) {
        var snapshot = latest;
        if (snapshot.at().isBefore(clock.instant().minusSeconds(1))) {
            // Anyone may ask, so many questions at once must not mean much work.
            snapshot = new Snapshot(clock.instant(), sales.speeds(clock.instant()));
            latest = snapshot;
        }
        var all = snapshot.speeds().stream()
                .filter(speed -> storeId == null || speed.product().storeId().equals(storeId))
                .filter(speed -> missing(speed, coverMinutes) > 0)
                // What runs out first, and among those what sells fastest.
                .sorted(Comparator.comparingDouble((Speed speed) -> speed.available() / speed.perMinute())
                        .thenComparing(Comparator.comparingDouble(Speed::perMinute).reversed())
                        .thenComparing(speed -> speed.product().storeId())
                        .thenComparing(speed -> speed.product().productId()))
                .toList();
        return new Suggestions(snapshot.at(), coverMinutes, all.size(),
                all.stream().limit(limit).map(speed -> suggestion(speed, coverMinutes)).toList());
    }

    private static int missing(Speed speed, int coverMinutes) {
        return (int) Math.min(Integer.MAX_VALUE, Math.ceil(speed.perMinute() * coverMinutes) - speed.available());
    }

    private static Suggestion suggestion(Speed speed, int coverMinutes) {
        long minutesLeft = (long) (speed.available() / speed.perMinute());
        long minutes = speed.inStock().toMinutes();
        var sold = minutes < 5 ? "Sold %d after less than 5 minutes in stock, counted as 5.".formatted(speed.sold())
                : "Sold %d in %d minutes in stock.".formatted(speed.sold(), minutes);
        var left = speed.available() == 0 ? "Sold out now."
                : "%d left, enough for about %d minutes.".formatted(speed.available(), minutesLeft);
        return new Suggestion(speed.product().storeId(), speed.product().productId(), speed.available(), speed.sold(),
                Math.round(speed.perMinute() * 600) / 10.0, minutesLeft, missing(speed, coverMinutes),
                sold + " " + left);
    }
}
