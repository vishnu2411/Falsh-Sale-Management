package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Cause;
import com.flashsale.ops.InvestigationReport.Signal;
import com.flashsale.ops.MonitoringClient.Series;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Compares numbers that show trouble early with the point where they start to be a problem. */
@Component
class SignalCheck {

    static final String DATABASE_WAITING = "requests waiting for a database connection";

    private enum Watched {
        DATABASE(DATABASE_WAITING, "hikaricp_connections_pending", 5),
        OUTBOX_AGE("age in seconds of the oldest event not yet sent to Kafka", "flashsale_outbox_oldest_seconds", 15),
        CHECKOUTS("checkouts in progress", "flashsale_checkout_waiting", 50),
        RESERVES("reservations waiting to be written", "flashsale_reserve_waiting", 500),
        CPU("share of the server's processors in use",
                "label_replace(max(system_cpu_usage), \"service\", \"all\", \"\", \"\")", 0.9),
        REDIS("Redis not working (1 = yes)", "1 - flashsale_redis_working", 0.5),
        OVERSOLD("products oversold", "flashsale_stock_oversold", 0.5);

        private final String title;
        private final String promql;
        private final double problemFrom;

        Watched(String title, String promql, double problemFrom) {
            this.title = title;
            this.promql = promql;
            this.problemFrom = problemFrom;
        }
    }

    record Result(List<Signal> signals, List<Cause> causes) {
    }

    private final MonitoringClient monitoring;
    private final When when;

    SignalCheck(MonitoringClient monitoring, When when) {
        this.monitoring = monitoring;
        this.when = when;
    }

    Result check(Period period) {
        var result = new Result(new ArrayList<>(), new ArrayList<>());
        var withoutRedis = new ArrayList<String>();
        for (var watched : Watched.values()) {
            var query = "max by (service) (" + watched.promql + ")";
            for (var series : monitoring.range(query, period.withBefore(), period.step())) {
                signal(watched, series, period).ifPresent(signal -> {
                    result.signals().add(signal);
                    switch (watched) {
                        case REDIS -> withoutRedis.add(signal.service() + " from about " + signal.at());
                        case OUTBOX_AGE -> result.causes().add(new Cause(
                                "Events of " + signal.service() + " did not reach Kafka", evidence(signal)));
                        case OVERSOLD -> result.causes().add(new Cause(
                                "Stock was oversold, which must never happen", evidence(signal)));
                        default -> {
                            // High numbers here can also be the result of a problem, so they are shown but not blamed.
                        }
                    }
                });
            }
        }
        if (!withoutRedis.isEmpty()) {
            result.causes().add(new Cause("Redis did not answer. Services carry on without it, more slowly and without "
                    + "limits per user", withoutRedis));
        }
        return result;
    }

    /** Empty if the number stayed below the point where it is a problem. */
    private Optional<Signal> signal(Watched watched, Series series, Period period) {
        return series.highest(period).filter(worst -> worst.value() >= watched.problemFrom)
                .map(worst -> new Signal(watched.title, series.label("service", ""), PromQl.round(worst.value()),
                        when.show(worst.at()),
                        series.highest(period.before()).map(before -> PromQl.round(before.value())).orElse(0.0)));
    }

    private static List<String> evidence(Signal signal) {
        return List.of("%s: %s in %s at %s, and at most %s in the period before".formatted(signal.name(),
                signal.worst(), signal.service(), signal.at(), signal.before()));
    }
}
