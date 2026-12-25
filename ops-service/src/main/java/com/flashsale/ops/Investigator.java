package com.flashsale.ops;

import com.flashsale.ops.MonitoringClient.Line;
import com.flashsale.ops.MonitoringClient.Point;
import com.flashsale.ops.MonitoringClient.Series;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Gathers what the metrics, logs and alerts say about one period and compares it with the period before. Simple rules
 * then name possible causes. Everything is worked out here instead of by the AI, so the same question always gets the
 * same numbers.
 */
@Component
class Investigator {

    /** How often Prometheus reads the services. */
    private static final Duration SCRAPE = Duration.ofSeconds(5);
    /**
     * Every request to the site, as buyers see it. Not closed, so that more labels can follow. This handler runs once
     * for each request, whereas others are counted several times.
     */
    static final String EDGE = "caddy_http_request_duration_seconds_count{handler=\"request_body\"";
    private static final int SLICES = 10;
    private static final int LINES_PER_SLICE = 500;

    /**
     * What changes from one line to the next, so that lines saying the same thing can be counted together. The status
     * in "answered 503" stays, because it does not say the same as "answered 200".
     */
    private static final Pattern VARIABLE = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f-]{27}|@[0-9a-f]+|\\b[0-9a-f]{12,}\\b|(?<!answered )(?<!\\d)\\d+(\\.\\d+)*");
    private static final Pattern STOPPED_OR_STARTED = Pattern.compile(
            "(?i)shutdown|shutting down|terminating|shut down|ready to accept|server started");
    private static final String INFRASTRUCTURE = "{service=~\"postgres|kafka|redis\"} |~ "
            + "\"(?i)shutdown|shutting down|terminat|shut down|fatal|panic|out of memory|no space|ready to accept|server started\"";

    record Errors(String service, String endpoint, String status, long count, long before, String first, String last,
                  String worstMinute) {
    }

    record Slow(String service, String endpoint, double worstP95Seconds, String at, Double beforeP95Seconds) {
    }

    record Signal(String name, String service, double worst, String at, double before) {
    }

    record Messages(String service, String level, String message, long count, String first, String last,
                    String exampleCorrelationId) {
    }

    record Alert(String name, String about, String from, String to) {
    }

    record Cause(String cause, List<String> evidence) {
    }

    record Report(String from, String to, String comparedWithFrom, long requests, long requestsBefore,
                  List<Cause> likelyCauses, List<Errors> buyersSaw, List<Errors> serverErrors, List<Errors> refusals, List<Slow> slowest,
                  List<Signal> signals, List<Alert> alerts, List<Messages> warningsAndErrors,
                  List<String> infrastructureLog, List<String> notes) {
    }

    /** Numbers worth looking at when something is wrong. The second value is where they start to be a problem. */
    private enum Watched {
        DATABASE_WAITING("requests waiting for a database connection", "hikaricp_connections_pending", 5),
        OUTBOX_AGE("age in seconds of the oldest event not yet sent to Kafka", "flashsale_outbox_oldest_seconds", 15),
        CHECKOUTS_WAITING("checkouts in progress", "flashsale_checkout_waiting", 50),
        RESERVES_WAITING("reservations waiting to be written", "flashsale_reserve_waiting", 500),
        CPU("share of the server's processors in use", "label_replace(max(system_cpu_usage), \"service\", \"all\", \"\", \"\")", 0.9),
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

    private final MonitoringClient monitoring;
    private final When when;

    Investigator(MonitoringClient monitoring, When when) {
        this.monitoring = monitoring;
        this.when = when;
    }

    Report investigate(Instant from, Instant to) {
        var length = Duration.between(from, to);
        var before = from.minus(length);
        var step = step(length);
        var notes = new ArrayList<String>();
        var causes = new ArrayList<Cause>();

        // One query covers both periods.
        var requests = monitoring.range("sum by (service, uri, status) "
                + "(http_server_requests_seconds_count{uri!~\"/actuator.*|UNKNOWN\"})", before.minus(step), to, step);
        var serverErrors = errors(requests, "5\\d\\d", from, before);
        var refusals = errors(requests, "409|429", from, before);
        var edge = monitoring.range("label_replace(label_replace(sum by (code) (" + EDGE + "}), \"status\", \"$1\", \"code\", \"(.*)\"), "
                + "\"service\", \"edge\", \"\", \"\")", before.minus(step), to, step);
        var buyersSaw = errors(edge, "5\\d\\d", from, before);
        long unanswered = buyersSaw.stream().mapToLong(Errors::count).sum()
                - serverErrors.stream().mapToLong(Errors::count).sum();
        if (unanswered > 0) {
            notes.add(unanswered + " failed requests are in no service's own numbers or logs, because the edge proxy could not "
                    + "get an answer from the service");
        }
        long total = sum(edge, from, to);
        long totalBefore = sum(edge, before, from);
        if (total == 0) {
            notes.add("The site got no requests in this period");
        }
        if (totalBefore == 0) {
            notes.add("There were no requests in the period before, so there is nothing normal to compare with");
        }

        var weak = services(before, from, to, causes);
        var infrastructure = monitoring.logs(INFRASTRUCTURE, from, to, 200);
        infrastructureStops(infrastructure, causes);

        var messages = messages(from, to, notes);
        var signals = signals(before, from, to, step, causes);
        database(messages, signals, causes);
        said(messages, "Inventory did not answer", "Checkout got no answer from the inventory service in time", causes);
        said(messages, "Could not send events", "Events could not be sent for a while. They wait in the outbox until it works", causes);
        said(messages, "dead-letter topic", "A reader could not handle some events and set them aside", causes);
        causes.addAll(weak);
        if (causes.isEmpty()) {
            notes.add("No rule matched. Look at the messages and signals, or search further");
        }
        return new Report(when.show(from), when.show(to), when.show(before), total, totalBefore, causes, buyersSaw, serverErrors,
                refusals, slowest(before, from, to, step), signals, alerts(from, to, step), messages,
                group(infrastructure).stream().limit(15)
                .map(line -> line.first() + " " + line.service() + ": " + line.message() + (line.count() > 1 ? " (" + line.count()
                        + " similar)" : "")).toList(), notes);
    }

    static Duration step(Duration length) {
        // At most about 400 points, however long the period is.
        return Duration.ofSeconds(Math.max(SCRAPE.toSeconds(), length.toSeconds() / 400));
    }

    /**
     * How much a counter rose at each point. Prometheus's own increase() misses the first errors: a counter for an
     * error that never happened before does not exist until then.
     */
    static List<Point> rises(Series series, Instant from, Instant to) {
        var rises = new ArrayList<Point>();
        double previous = 0;
        for (var point : series.points()) {
            // A counter that went down belongs to a program that restarted, and counts from 0 again.
            double rise = point.value() >= previous ? point.value() - previous : point.value();
            previous = point.value();
            boolean firstOfAll = point == series.points().getFirst() && !point.at().isAfter(from);
            if (rise > 0 && !firstOfAll && point.at().isAfter(from) && !point.at().isAfter(to)) {
                rises.add(new Point(point.at(), rise));
            }
        }
        return rises;
    }

    private static long sum(List<Series> all, Instant from, Instant to) {
        return Math.round(all.stream().flatMap(series -> rises(series, from, to).stream()).mapToDouble(Point::value).sum());
    }

    private List<Errors> errors(List<Series> requests, String status, Instant from, Instant before) {
        var errors = new ArrayList<Errors>();
        for (var series : requests) {
            if (!series.labels().getOrDefault("status", "").matches(status)) {
                continue;
            }
            var rises = rises(series, from, Instant.MAX);
            if (rises.isEmpty()) {
                continue;
            }
            var minutes = new LinkedHashMap<Instant, Double>();
            rises.forEach(rise -> minutes.merge(rise.at().truncatedTo(ChronoUnit.MINUTES), rise.value(),
                    Double::sum));
            var worst = minutes.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
            errors.add(new Errors(series.labels().get("service"), series.labels().getOrDefault("uri", "all requests"), series.labels().get("status"),
                    Math.round(rises.stream().mapToDouble(Point::value).sum()), sum(List.of(series), before, from),
                    when.show(rises.getFirst().at()), when.show(rises.getLast().at()),
                    when.show(worst.getKey()) + ": " + Math.round(worst.getValue())));
        }
        errors.sort(Comparator.comparingLong(Errors::count).reversed());
        return errors.stream().limit(20).toList();
    }

    /**
     * Services that did not answer or were restarted. The shape of the gap says a lot about what happened.
     *
     * @return hints too weak to be named among the first
     */
    private List<Cause> services(Instant before, Instant from, Instant to, List<Cause> causes) {
        var step = step(Duration.between(before, to));
        var starts = new LinkedHashMap<String, Instant>();
        for (var series : monitoring.range("max by (instance) (process_start_time_seconds)", before, to, step)) {
            starts.put(name(series), Instant.ofEpochMilli((long) (series.points().getLast().value() * 1000)));
        }
        var ups = monitoring.range("up", from, to, SCRAPE);
        var stopped = monitoring.logs("{level=\"INFO\"} |= \"Commencing graceful shutdown\"", from, to, 50);
        var busy = new ArrayList<Cause>();
        for (var series : ups) {
            var name = name(series);
            var down = series.points().stream().filter(point -> point.value() == 0).toList();
            var started = starts.get(name);
            var evidence = new ArrayList<String>();
            if (!down.isEmpty()) {
                evidence.add("Prometheus could not read it from " + when.show(down.getFirst().at()) + " to "
                        + when.show(down.getLast().at()) + " (" + down.size() + " tries, one every 5 seconds)");
            }
            if (started != null && started.isAfter(from) && started.isBefore(to)) {
                evidence.add("Its current process started at " + when.show(started));
                var asked = stopped.stream().filter(line -> line.service().equals(name)).findFirst();
                evidence.add(asked.map(line -> "It was asked to stop at " + when.show(line.at()) + " and did so in good order")
                        .orElse("It logged no orderly shutdown in this period, which fits a crash, a kill or running out of memory"));
                causes.add(new Cause(name + " stopped and was started again", evidence));
            } else if (down.size() > 1) {
                evidence.add("Its process was not replaced, which fits a program that hung, was frozen or was cut off from "
                        + "the network" + (down.getLast() == series.points().getLast() ? ". It is still not answering" : ""));
                causes.add(new Cause(name + " did not answer", evidence));
            } else if (!down.isEmpty()) {
                busy.add(new Cause(name + " missed a single reading. That alone may only mean that it was busy", evidence));
            }
        }
        return busy;
    }

    static String name(Series series) {
        return series.labels().getOrDefault("instance", "?").replaceAll(":\\d+$", "");
    }

    private void infrastructureStops(List<Line> lines, List<Cause> causes) {
        for (var service : List.of("postgres", "kafka", "redis")) {
            var stops = group(lines.stream()
                    .filter(line -> line.service().equals(service) && STOPPED_OR_STARTED.matcher(line.text()).find()).toList())
                    .stream().limit(4)
                    .map(line -> line.first() + " " + line.message()).toList();
            if (!stops.isEmpty()) {
                causes.add(new Cause(service + " was stopped or restarted", stops));
            }
        }
    }

    /** One service without a connection has a problem of its own. Several at the same time share only the database server. */
    private static void database(List<Messages> messages, List<Signal> signals, List<Cause> causes) {
        var services = new TreeSet<String>();
        var evidence = new ArrayList<String>();
        for (var group : messages) {
            if (group.message().contains("The database is not available")) {
                services.add(group.service());
                evidence.add(evidence(group));
            }
        }
        for (var signal : signals) {
            if (signal.name().equals(Watched.DATABASE_WAITING.title)) {
                services.add(signal.service().replace("-service", ""));
                evidence.add("%s requests in %s waited for a database connection at %s".formatted(signal.worst(),
                        signal.service(), signal.at()));
            }
        }
        if (services.size() > 1) {
            causes.addFirst(new Cause("PostgreSQL did not answer. " + String.join(", ", services)
                    + " all lost it at the same time, and the database server is all they share", evidence));
        } else if (services.size() == 1) {
            causes.add(new Cause(services.first() + " had more work than database connections", evidence));
        }
    }

    private static String evidence(Messages group) {
        return "%s logged %d times from %s to %s: %s".formatted(group.service(), group.count(), group.first(), group.last(),
                group.message());
    }

    /** A rule for what our own services say when something they need fails. */
    private static void said(List<Messages> messages, String text, String cause, List<Cause> causes) {
        var evidence = messages.stream().filter(group -> group.message().contains(text)).limit(3)
                .map(Investigator::evidence).toList();
        if (!evidence.isEmpty()) {
            causes.add(new Cause(cause, evidence));
        }
    }

    private List<Signal> signals(Instant before, Instant from, Instant to, Duration step, List<Cause> causes) {
        var signals = new ArrayList<Signal>();
        var withoutRedis = new ArrayList<String>();
        for (var watched : Watched.values()) {
            for (var series : monitoring.range("max by (service) (" + watched.promql + ")", before, to, step)) {
                var worst = worst(series, from, to);
                var worstBefore = worst(series, before, from);
                if (worst == null || worst.value() < watched.problemFrom) {
                    continue;
                }
                var signal = new Signal(watched.title, series.labels().getOrDefault("service", ""), round(worst.value()),
                        when.show(worst.at()), worstBefore == null ? 0 : round(worstBefore.value()));
                signals.add(signal);
                var evidence = List.of("%s: %s in %s at %s, and at most %s in the period before".formatted(signal.name(),
                        signal.worst(), signal.service(), signal.at(), signal.before()));
                switch (watched) {
                    case REDIS -> withoutRedis.add(signal.service() + " from about " + signal.at());
                    case OUTBOX_AGE -> causes.add(new Cause("Events of " + signal.service() + " did not reach Kafka", evidence));
                    case OVERSOLD -> causes.add(new Cause("Stock was oversold, which must never happen", evidence));
                    default -> {
                        // High numbers here can also be the result of a problem, so they are shown but not blamed.
                    }
                }
            }
        }
        if (!withoutRedis.isEmpty()) {
            causes.add(new Cause("Redis did not answer. Services carry on without it, more slowly and without limits per user",
                    withoutRedis));
        }
        return signals;
    }

    private static Point worst(Series series, Instant from, Instant to) {
        return series.points().stream().filter(point -> !point.at().isBefore(from) && point.at().isBefore(to))
                .max(Comparator.comparingDouble(Point::value)).orElse(null);
    }

    private List<Slow> slowest(Instant before, Instant from, Instant to, Duration step) {
        var all = new ArrayList<Slow>();
        // The edge also counts the time a request waits before a frozen or overloaded service even begins with it.
        // Buying is POST and looking is GET. Together, the many fast lists would hide a slow purchase.
        for (var series : monitoring.range("histogram_quantile(0.95, sum by (service, uri, le) "
                + "(rate(http_server_requests_seconds_bucket{uri!~\"/actuator.*|UNKNOWN\"}[30s]))) or label_replace("
                + "histogram_quantile(0.95, sum by (method, le) (rate(" + EDGE.replace("_count", "_bucket") + "}[30s]))), "
                + "\"service\", \"edge\", \"\", \"\")", before, to, step)) {
            var worst = worst(series, from, to);
            var worstBefore = worst(series, before, from);
            if (worst != null) {
                all.add(new Slow(series.labels().get("service"),
                        series.labels().getOrDefault("uri", "all " + series.labels().get("method") + " requests"), round(worst.value()),
                        when.show(worst.at()), worstBefore == null ? null : round(worstBefore.value())));
            }
        }
        all.sort(Comparator.comparingDouble(Slow::worstP95Seconds).reversed());
        return all.stream().limit(5).toList();
    }

    private List<Alert> alerts(Instant from, Instant to, Duration step) {
        return monitoring.range("ALERTS{alertstate=\"firing\"}", from, to, step).stream()
                .map(series -> new Alert(series.labels().get("alertname"),
                        series.labels().getOrDefault("instance", series.labels().getOrDefault("service", "")),
                        when.show(series.points().getFirst().at()), when.show(series.points().getLast().at())))
                .toList();
    }

    /**
     * Reads the same number of lines from each part of the period. One read from the start would show only the first
     * moments of a big failure.
     */
    private List<Messages> messages(Instant from, Instant to, List<String> notes) {
        var lines = new ArrayList<Line>();
        var slice = Duration.between(from, to).dividedBy(SLICES);
        boolean all = true;
        for (int i = 0; i < SLICES; i++) {
            var start = from.plus(slice.multipliedBy(i));
            // Caddy writes its level in small letters, and it is no label because it is not where our services put it.
            for (var query : List.of("{level=~\"WARN|ERROR\"}", "{service=\"edge\"} |= \"\\\"level\\\":\\\"error\\\"\"")) {
                var some = monitoring.logs(query, start, start.plus(slice), LINES_PER_SLICE);
                all &= some.size() < LINES_PER_SLICE;
                lines.addAll(some);
            }
        }
        if (!all) {
            notes.add("There were more warnings and errors than were read, so their counts are too low");
        }
        return group(lines).stream().sorted(Comparator.comparingLong(Messages::count).reversed()).limit(25).toList();
    }

    /** Puts lines that say the same into one, in the order in which they first appeared. */
    private List<Messages> group(Collection<Line> lines) {
        var groups = new LinkedHashMap<List<String>, List<Line>>();
        for (var line : lines) {
            var text = VARIABLE.matcher(line.message()).replaceAll("#");
            groups.computeIfAbsent(List.of(line.service(), line.level(), text), key -> new ArrayList<>()).add(line);
        }
        return groups.entrySet().stream()
                .map(group -> {
                    var message = group.getValue().getFirst().message();
                    var example = group.getValue().stream().map(Line::correlationId).filter(id -> !id.isEmpty()).findFirst();
                    return new Messages(group.getKey().get(0), group.getKey().get(1),
                            message.substring(0, Math.min(300, message.length())), group.getValue().size(),
                            when.show(group.getValue().getFirst().at()), when.show(group.getValue().getLast().at()),
                            example.orElse(null));
                })
                .toList();
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }
}
