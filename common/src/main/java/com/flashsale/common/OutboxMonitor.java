package com.flashsale.common;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;

/** Shows how far sending is behind. A growing outbox is the first sign that Kafka or the relay has a problem. */
class OutboxMonitor implements MeterBinder {

    private record Backlog(long events, double oldestSeconds) {
    }

    private final JdbcClient jdbc;
    private volatile Backlog backlog = new Backlog(0, 0);

    OutboxMonitor(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry meters) {
        meters.gauge("flashsale.outbox.waiting", this, it -> it.backlog.events());
        meters.gauge("flashsale.outbox.oldest.seconds", this, it -> it.backlog.oldestSeconds());
    }

    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    void look() {
        backlog = jdbc.sql("""
                        SELECT count(*) AS events,
                               coalesce(extract(epoch FROM now() - min(created_at)), 0)::float8 AS oldest_seconds
                        FROM outbox WHERE published_at IS NULL
                        """).query(Backlog.class).single();
    }
}
