package com.flashsale.inventory;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import java.util.function.ToLongFunction;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Adds up all stock now and then, for the dashboard. "Oversold" must always be 0. */
@Component
class StockMonitor {

    private record Totals(long available, long held, long sold, long oversold) {
    }

    private final JdbcClient jdbc;
    private volatile Totals totals = new Totals(0, 0, 0, 0);

    StockMonitor(JdbcClient jdbc) {
        this.jdbc = jdbc;
        gauge("available", Totals::available);
        gauge("held", Totals::held);
        gauge("sold", Totals::sold);
        Metrics.gauge("flashsale.stock.oversold", this, it -> it.totals.oversold());
    }

    private void gauge(String state, ToLongFunction<Totals> value) {
        Metrics.gauge("flashsale.stock.level", Tags.of("state", state), this,
                it -> value.applyAsLong(it.totals));
    }

    @Scheduled(fixedDelayString = "${flashsale.stock-monitor-interval}")
    void look() {
        totals = jdbc.sql("""
                        SELECT coalesce(sum(available), 0) AS available, coalesce(sum(held), 0) AS held,
                               coalesce(sum(sold), 0) AS sold,
                               coalesce(sum(greatest(held + sold - initial, 0)), 0) AS oversold
                        FROM stock
                        """).query(Totals.class).single();
    }
}
