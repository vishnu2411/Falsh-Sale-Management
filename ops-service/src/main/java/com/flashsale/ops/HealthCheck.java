package com.flashsale.ops;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** How the whole system is doing at this moment. */
@Component
class HealthCheck {

    record Health(String at, List<String> servicesUp, List<String> servicesDown, List<String> alertsFiring,
                  Map<String, Double> lastFiveMinutes) {
    }

    private final MonitoringClient monitoring;
    private final When when;

    HealthCheck(MonitoringClient monitoring, When when) {
        this.monitoring = monitoring;
        this.when = when;
    }

    Health now() {
        var now = when.now();
        var up = new TreeSet<String>();
        var down = new TreeSet<String>();
        monitoring.at("up", now).forEach(series ->
                (series.points().getFirst().value() == 1 ? up : down).add(series.instance()));
        var alerts = monitoring.at(PromQl.FIRING_ALERTS, now).stream()
                .map(series -> series.label("alertname", null) + " " + series.alertSubject()).toList();
        return new Health(when.show(now), List.copyOf(up), List.copyOf(down), alerts, numbers(now));
    }

    /** In this order, because the AI reads from the top. A number without data is null. */
    private Map<String, Double> numbers(Instant now) {
        var queries = new LinkedHashMap<String, String>();
        queries.put("requests_per_second", "sum(rate(" + PromQl.EDGE_REQUESTS + "}[5m]))");
        queries.put("failed_requests_per_second", "sum(rate(" + PromQl.EDGE_REQUESTS + ",code=~\"5..\"}[5m]))");
        queries.put("p95_seconds", "histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket"
                + PromQl.REAL_ENDPOINTS + "[5m])))");
        queries.put("orders_confirmed", "sum(increase(flashsale_orders_total{status=\"CONFIRMED\"}[5m]))");
        queries.put("orders_cancelled", "sum(increase(flashsale_orders_total{status=\"CANCELLED\"}[5m]))");
        queries.put("products_oversold", "max(flashsale_stock_oversold)");
        queries.put("oldest_unsent_event_seconds", "max(flashsale_outbox_oldest_seconds)");

        var numbers = new LinkedHashMap<String, Double>();
        queries.forEach((name, query) -> numbers.put(name, number(query, now)));
        return numbers;
    }

    private Double number(String promql, Instant now) {
        return monitoring.at(promql, now).stream().findFirst()
                .map(series -> PromQl.round(series.points().getFirst().value())).orElse(null);
    }
}
