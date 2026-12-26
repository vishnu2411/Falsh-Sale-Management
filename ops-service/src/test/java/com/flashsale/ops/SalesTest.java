package com.flashsale.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.common.ProductKey;
import com.flashsale.ops.Sales.Change;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class SalesTest {

    static final Instant EIGHT = Instant.parse("2026-12-24T14:30:00Z");
    final Sales sales = new Sales();
    long version;

    /** @param minute after eight o'clock */
    void event(String product, double minute, int available, int sold, boolean seeded) {
        sales.changed(new Change(new ProductKey("s1", product), available, sold, ++version, seeded, at(minute)));
    }

    static Instant at(double minute) {
        return EIGHT.plusMillis((long) (minute * 60_000));
    }

    Restock.Suggestions suggest(double minute, int cover) {
        return new Restock(sales, Clock.fixed(at(minute), ZoneOffset.UTC)).suggest(null, cover, 10);
    }

    @Test
    void coversTheAskedTimeAtTheSpeedOfTheLastHour() {
        event("milk", 0, 100, 0, true);
        event("milk", 10, 60, 40, false);

        // 40 in 20 minutes is 2 a minute. An hour needs 120, and 60 are there.
        assertThat(suggest(20, 60).suggestions()).singleElement().satisfies(milk -> {
            assertThat(milk.soldPerHour()).isEqualTo(120);
            assertThat(milk.runsOutInMinutes()).isEqualTo(30);
            assertThat(milk.suggestedQuantity()).isEqualTo(60);
        });
        assertThat(suggest(20, 30).suggestions()).as("enough for half an hour").isEmpty();
    }

    @Test
    void timeSoldOutDoesNotMakeAProductLookSlow() {
        event("milk", 0, 100, 0, true);
        event("milk", 10, 0, 100, false);

        assertThat(suggest(50, 60).suggestions()).singleElement().satisfies(milk -> {
            assertThat(milk.soldPerHour()).isEqualTo(600);
            assertThat(milk.suggestedQuantity()).isEqualTo(600);
            assertThat(milk.reason()).contains("Sold 100 in 10 minutes in stock", "Sold out now");
        });
    }

    @Test
    void aFewSecondsOfSellingAreNotStretchedToAnHour() {
        event("milk", 0, 5, 0, true);
        event("milk", 0.05, 0, 5, false);

        assertThat(suggest(1, 60).suggestions().getFirst().soldPerHour()).isEqualTo(60);
    }

    @Test
    void repeatedAndLateEventsChangeNothing() {
        var milk = new ProductKey("s1", "milk");
        for (int i = 0; i < 2; i++) {
            sales.changed(new Change(milk, 10, 0, 1, true, at(0)));
            sales.changed(new Change(milk, 0, 10, 3, false, at(2)));
            sales.changed(new Change(milk, 5, 5, 2, false, at(1)));
        }
        assertThat(sales.speeds(at(3))).singleElement().satisfies(speed -> {
            assertThat(speed.sold()).isEqualTo(10);
            assertThat(speed.available()).isZero();
        });
    }

    @Test
    void newStockAndUnitsSoldBeforeWeLookedDoNotCount() {
        event("milk", 0, 50, 50, false);
        assertThat(sales.speeds(at(1))).as("we do not know when the 50 were sold").isEmpty();
        event("milk", 1, 10, 90, false);
        assertThat(sales.speeds(at(1)).getFirst().sold()).isEqualTo(40);
        event("milk", 2, 100, 0, true);
        assertThat(sales.speeds(at(3))).as("a new sale begins").isEmpty();
    }

    @Test
    void salesOlderThanAnHourAreForgotten() {
        event("milk", 0, 100, 0, true);
        event("milk", 1, 50, 50, false);
        assertThat(suggest(62.5, 60).suggestions()).isEmpty();
    }

    @Test
    void whatRunsOutFirstComesFirst() {
        event("slow", 0, 100, 0, true);
        event("fast", 0, 100, 0, true);
        event("gone", 0, 100, 0, true);
        event("slow", 10, 40, 60, false);
        event("fast", 10, 10, 90, false);
        event("gone", 10, 0, 100, false);
        assertThat(suggest(10, 60).suggestions()).extracting(Restock.Suggestion::productId)
                .containsExactly("gone", "fast", "slow");
    }
}
