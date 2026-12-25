package com.flashsale.ops;

import com.flashsale.common.ValidId;
import com.flashsale.ops.MonitoringClient.Line;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tools an AI app can call. All of them only read. They write their own JSON, because the MCP library would name
 * the fields differently from our API.
 */
@Component
class OpsTools {

    private static final Pattern SUBJECT = Pattern.compile("(?i)\\b(?:order|reservation) ([0-9a-f-]{36})");
    private static final Duration LONGEST = Duration.ofHours(6);

    record Health(String at, List<String> servicesUp, List<String> servicesDown, List<String> alertsFiring,
                  Map<String, Object> lastFiveMinutes) {
    }

    record Logs(String from, String to, int lines, boolean more, List<LogLine> log) {
    }

    record LogLine(String at, String service, String level, String message, String error, String correlationId) {
    }

    record Graph(Map<String, String> labels, List<List<Object>> points) {
    }

    record Metrics(int series, List<Graph> shown) {
    }

    private final Investigator investigator;
    private final MonitoringClient monitoring;
    private final Restock restock;
    private final When when;
    private final JsonMapper json;

    OpsTools(Investigator investigator, MonitoringClient monitoring, Restock restock, When when, JsonMapper json) {
        this.investigator = investigator;
        this.monitoring = monitoring;
        this.restock = restock;
        this.when = when;
        this.json = json;
    }

    @McpTool(name = "system_health", title = "How the system is doing now",
            description = "Which services are up, which alerts fire, and traffic, errors, speed and orders of the last 5 minutes.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String health() {
        var now = when.now();
        var up = new TreeSet<String>();
        var down = new TreeSet<String>();
        monitoring.at("up", now).forEach(series -> (series.points().getFirst().value() == 1 ? up : down)
                .add(Investigator.name(series)));
        var alerts = monitoring.at("ALERTS{alertstate=\"firing\"}", now).stream()
                .map(series -> series.labels().get("alertname") + " " + series.labels().getOrDefault("instance",
                        series.labels().getOrDefault("service", ""))).toList();
        var numbers = new LinkedHashMap<String, Object>();
        numbers.put("requests_per_second", number("sum(rate(" + Investigator.EDGE + "}[5m]))", now));
        numbers.put("failed_requests_per_second", number("sum(rate(" + Investigator.EDGE + ",code=~\"5..\"}[5m]))", now));
        numbers.put("p95_seconds", number("histogram_quantile(0.95, sum by (le) "
                + "(rate(http_server_requests_seconds_bucket{uri!~\"/actuator.*|UNKNOWN\"}[5m])))", now));
        numbers.put("orders_confirmed", number("sum(increase(flashsale_orders_total{status=\"CONFIRMED\"}[5m]))", now));
        numbers.put("orders_cancelled", number("sum(increase(flashsale_orders_total{status=\"CANCELLED\"}[5m]))", now));
        numbers.put("products_oversold", number("max(flashsale_stock_oversold)", now));
        numbers.put("oldest_unsent_event_seconds", number("max(flashsale_outbox_oldest_seconds)", now));
        return json.writeValueAsString(new Health(when.show(now), List.copyOf(up), List.copyOf(down), alerts, numbers));
    }

    private Double number(String promql, Instant now) {
        return monitoring.at(promql, now).stream().findFirst()
                .map(series -> Math.round(series.points().getFirst().value() * 1000) / 1000.0).orElse(null);
    }

    @McpTool(name = "investigate", title = "Explain what went wrong in a period",
            description = """
                    Start here for "why did checkout errors spike at 20:03?". Compares a period with the equally long one \
                    before it: failed and refused requests by endpoint, slow endpoints, services down or restarted, \
                    Redis, Kafka and database trouble, alerts, and warnings grouped by message with an example \
                    correlation ID for trace. likely_causes come from fixed rules, so check them against the times. \
                    A cause must begin before its effect. For a single time, ask for about 5 minutes on either side.""",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String investigate(@McpToolParam(description = "Start. " + When.FORMATS) String from,
                       @McpToolParam(description = "End, in the same formats. 10 minutes after the start if left out", required = false) String to) {
        var period = period(from, to, Duration.ofMinutes(10));
        return json.writeValueAsString(investigator.investigate(period.from(), period.to()));
    }

    @McpTool(name = "trace", title = "Follow one request or order",
            description = """
                    Every log line about one correlation ID, order ID or reservation ID, from all services, oldest first. \
                    Follows the order to its reservation and back, so it also finds the requests before and after.""",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String trace(@McpToolParam(description = "The correlation, order or reservation ID") String id,
               @McpToolParam(description = "Start. 24 hours ago if left out. " + When.FORMATS, required = false) String from) {
        // Checked, because it becomes part of a query.
        if (id.length() < 8 || !id.matches(ValidId.PATTERN)) {
            throw new IllegalArgumentException("Not an ID: give 8 to 64 letters, digits, dots, dashes or underscores");
        }
        var now = when.now().plusSeconds(1);
        var start = from == null ? now.minus(Duration.ofHours(24)) : when.parse(from);
        var lines = new LinkedHashSet<Line>();
        var asked = new LinkedHashSet<String>();
        var next = new LinkedHashSet<>(List.of(id));
        // The ID, then what its lines mention, then what those mention: reserve, checkout, payment and notification.
        for (int round = 0; round < 3 && !next.isEmpty(); round++) {
            asked.addAll(next);
            var found = monitoring.logs("{service=~\".+\"} |~ \"" + String.join("|", next).replace(".", "[.]") + "\"",
                    start, now, 300);
            lines.addAll(found);
            next.clear();
            for (var line : found) {
                if (line.correlationId().matches(ValidId.PATTERN)) {
                    next.add(line.correlationId());
                }
                SUBJECT.matcher(line.message()).results().forEach(subject -> next.add(subject.group(1)));
            }
            next.removeAll(asked);
            // One background job may touch many orders. Following them all would bury the one asked about.
            while (next.size() > 10) {
                next.removeLast();
            }
        }
        return logs(start, now, List.copyOf(lines), 300);
    }

    @McpTool(name = "search_logs", title = "Search the logs",
            description = "Log lines containing a text, oldest first. Services: edge, catalog, inventory, checkout, "
                    + "notifications, ops, postgres, kafka, redis.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String searchLogs(@McpToolParam(description = "Text to find, ignoring capitals. All lines if left out", required = false) String text,
                    @McpToolParam(description = "Only this service", required = false) String service,
                    @McpToolParam(description = "Only WARN or ERROR lines of our own services", required = false) String level,
                    @McpToolParam(description = "Start. 15 minutes ago if left out. " + When.FORMATS, required = false) String from,
                    @McpToolParam(description = "End, in the same formats. Now if left out", required = false) String to,
                    @McpToolParam(description = "At most this many lines, up to 200. 50 if left out", required = false) Integer limit) {
        var period = period(from == null ? "15m ago" : from, to, null);
        var query = "{service=~" + quote(service == null ? ".+" : Pattern.compile("[^a-z]").matcher(service).replaceAll(""))
                + (level == null ? "" : ",level=" + quote(level.toUpperCase())) + "}"
                + (text == null || text.isBlank() ? "" : " |~ " + quote("(?i)" + text.replaceAll("[^\\p{L}\\p{N}\\s]", "\\\\$0")));
        int most = limit == null ? 50 : Math.clamp(limit, 1, 200);
        return logs(period.from(), period.to(), monitoring.logs(query, period.from(), period.to(), most), most);
    }

    private String logs(Instant from, Instant to, List<Line> lines, int most) {
        var shown = lines.stream().sorted(Comparator.comparing(Line::at)).limit(most)
                .map(line -> new LogLine(when.show(line.at()), line.service(), line.level(), cut(line.message(), 500),
                        cut(line.fields().path("error").path("message").asString(null), 300), line.correlationId()))
                .toList();
        return json.writeValueAsString(new Logs(when.show(from), when.show(to), shown.size(), lines.size() >= most, shown));
    }

    private static String cut(String text, int length) {
        return text == null || text.length() <= length ? text : text.substring(0, length) + "...";
    }

    /** Loki reads strings as Go does, which agrees with JSON. */
    private String quote(String text) {
        return json.writeValueAsString(text);
    }

    @McpTool(name = "query_metrics", title = "Query the metrics",
            description = """
                    Runs one PromQL query. Useful metrics: http_server_requests_seconds_count and _bucket {service, uri, status}, \
                    flashsale_reservations_total {result}, flashsale_orders_total {status}, flashsale_refused_total {reason}, \
                    flashsale_stock_level {state}, flashsale_stock_oversold, flashsale_outbox_waiting, \
                    flashsale_outbox_oldest_seconds, flashsale_catalog_delay_seconds_bucket, flashsale_redis_working, \
                    flashsale_waiting_rooms_open, hikaricp_connections_pending, system_cpu_usage, caddy_http_request_duration_seconds_count {handler="request_body", code} for what buyers see, up, ALERTS. \
                    The service label is catalog-service, inventory-service, checkout-service, notification-worker or ops-service.""",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String queryMetrics(@McpToolParam(description = "The query, such as sum by (status) (rate(http_server_requests_seconds_count[1m]))") String promql,
                         @McpToolParam(description = "Start. Only the current value if left out. " + When.FORMATS, required = false) String from,
                         @McpToolParam(description = "End, in the same formats. Now if left out", required = false) String to) {
        var all = from == null ? monitoring.at(promql, when.now()) : graph(promql, period(from, to, null));
        var shown = new ArrayList<Graph>();
        for (var series : all.stream().limit(30).toList()) {
            shown.add(new Graph(series.labels(), series.points().stream()
                    .map(point -> List.<Object>of(when.show(point.at()), point.value())).toList()));
        }
        return json.writeValueAsString(new Metrics(all.size(), shown));
    }

    private List<MonitoringClient.Series> graph(String promql, Period period) {
        // Sixty points show the shape without filling the AI's memory.
        long seconds = Math.max(5, Duration.between(period.from(), period.to()).toSeconds() / 60);
        return monitoring.range(promql, period.from(), period.to(), Duration.ofSeconds(seconds));
    }

    @McpTool(name = "restock_suggestions", title = "What to restock first",
            description = "Products that run out soon or are sold out, from how fast they sold in the last hour while in "
                    + "stock, with a suggested quantity and the reason.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String restockSuggestions(@McpToolParam(description = "Only this store", required = false) String store,
                                   @McpToolParam(description = "How many minutes the stock should last, up to 1440. 60 if left out", required = false) Integer minutes) {
        return json.writeValueAsString(
                restock.suggest(store, minutes == null ? 60 : Math.clamp(minutes, 1, 1440), 25));
    }

    private record Period(Instant from, Instant to) {
    }

    /** @param length how long the period is if no end is given, or null to end now */
    private Period period(String from, String to, Duration length) {
        var now = when.now();
        var start = when.parse(from);
        var end = to != null ? when.parse(to) : length != null ? start.plus(length) : now;
        end = end.isAfter(now) ? now : end;
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("The period from %s to %s is empty. It is now %s"
                    .formatted(when.show(start), when.show(end), when.show(now)));
        }
        if (Duration.between(start, end).compareTo(LONGEST) > 0) {
            throw new IllegalArgumentException("Ask for at most " + LONGEST.toHours() + " hours at a time");
        }
        return new Period(start, end);
    }
}
