package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Errors;
import com.flashsale.ops.InvestigationReport.Slow;
import com.flashsale.ops.MonitoringClient.Point;
import com.flashsale.ops.MonitoringClient.Series;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Counts failed, refused and slow requests, as the services and as the buyers saw them. */
@Component
class RequestCheck {

    private static final Pattern FAILED = Pattern.compile("5\\d\\d");
    private static final Pattern REFUSED = Pattern.compile("409|429");
    private static final int MOST_ERRORS = 20;
    private static final int MOST_SLOW = 5;

    private static final String BY_SERVICE = "sum by (service, uri, status) (http_server_requests_seconds_count"
            + PromQl.REAL_ENDPOINTS + ")";
    /** Gives the edge's numbers the same labels as those of the services. */
    private static final String AT_THE_EDGE = "label_replace(label_replace(sum by (code) (" + PromQl.EDGE_REQUESTS
            + "}), \"status\", \"$1\", \"code\", \"(.*)\"), \"service\", \"edge\", \"\", \"\")";
    /**
     * The edge also counts the time a request waits before a frozen or overloaded service even begins with it. Buying
     * is POST and looking is GET. Together, the many fast lists would hide a slow purchase.
     */
    private static final String P95 = "histogram_quantile(0.95, sum by (service, uri, le) "
            + "(rate(http_server_requests_seconds_bucket" + PromQl.REAL_ENDPOINTS + "[30s]))) or label_replace("
            + "histogram_quantile(0.95, sum by (method, le) (rate(" + PromQl.EDGE_BUCKETS + "}[30s]))), "
            + "\"service\", \"edge\", \"\", \"\")";

    record Result(long total, long totalBefore, List<Errors> buyersSaw, List<Errors> serverErrors,
                  List<Errors> refusals) {

        /** Failures that buyers saw and no service counted, because the edge got no answer from the service. */
        long unanswered() {
            return count(buyersSaw) - count(serverErrors);
        }

        private static long count(List<Errors> errors) {
            return errors.stream().mapToLong(Errors::count).sum();
        }
    }

    private final MonitoringClient monitoring;
    private final When when;

    RequestCheck(MonitoringClient monitoring, When when) {
        this.monitoring = monitoring;
        this.when = when;
    }

    Result check(Period period) {
        // One point more at the start, to know where each counter stood.
        var both = new Period(period.before().from().minus(period.step()), period.to());
        var services = monitoring.range(BY_SERVICE, both, period.step());
        var edge = monitoring.range(AT_THE_EDGE, both, period.step());
        return new Result(Rises.total(edge, period), Rises.total(edge, period.before()),
                errors(edge, FAILED, period), errors(services, FAILED, period), errors(services, REFUSED, period));
    }

    private List<Errors> errors(List<Series> requests, Pattern status, Period period) {
        return requests.stream().filter(series -> status.matcher(series.label("status", "")).matches())
                .flatMap(series -> errors(series, period).stream())
                .sorted(Comparator.comparingLong(Errors::count).reversed())
                .limit(MOST_ERRORS).toList();
    }

    private Optional<Errors> errors(Series series, Period period) {
        var rises = Rises.of(series, period);
        if (rises.isEmpty()) {
            return Optional.empty();
        }
        var minutes = new LinkedHashMap<Instant, Double>();
        rises.forEach(rise -> minutes.merge(rise.at().truncatedTo(ChronoUnit.MINUTES), rise.value(), Double::sum));
        var worst = minutes.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
        return Optional.of(new Errors(series.label("service", null), series.label("uri", "all requests"),
                series.label("status", null), Rises.total(rises), Rises.total(List.of(series), period.before()),
                when.show(rises.getFirst().at()), when.show(rises.getLast().at()),
                when.show(worst.getKey()) + ": " + Math.round(worst.getValue())));
    }

    /** The slowest endpoints first. */
    List<Slow> slowest(Period period) {
        return monitoring.range(P95, period.withBefore(), period.step()).stream()
                .flatMap(series -> series.highest(period).map(worst -> slow(series, worst, period)).stream())
                .sorted(Comparator.comparingDouble(Slow::worstP95Seconds).reversed())
                .limit(MOST_SLOW).toList();
    }

    private Slow slow(Series series, Point worst, Period period) {
        var before = series.highest(period.before()).map(point -> PromQl.round(point.value())).orElse(null);
        return new Slow(series.label("service", null),
                series.label("uri", "all " + series.label("method", null) + " requests"), PromQl.round(worst.value()),
                when.show(worst.at()), before);
    }
}
