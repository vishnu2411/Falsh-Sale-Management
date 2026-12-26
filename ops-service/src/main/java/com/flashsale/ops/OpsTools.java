package com.flashsale.ops;

import com.flashsale.ops.MonitoringClient.Series;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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

    private static final Duration DEFAULT_PERIOD = Duration.ofMinutes(10);
    private static final Duration DEFAULT_TRACE = Duration.ofHours(24);
    private static final int MOST_SERIES = 30;
    /** Shows the shape of a graph without filling the AI's memory. */
    private static final int GRAPH_POINTS = 60;
    private static final int MOST_SUGGESTIONS = 25;

    record Graph(Map<String, String> labels, List<List<Object>> points) {
    }

    record Metrics(int series, List<Graph> shown) {
    }

    private final Investigator investigator;
    private final HealthCheck healthCheck;
    private final LogSearch logSearch;
    private final MonitoringClient monitoring;
    private final Restock restock;
    private final When when;
    private final JsonMapper json;

    OpsTools(Investigator investigator, HealthCheck healthCheck, LogSearch logSearch, MonitoringClient monitoring,
             Restock restock, When when, JsonMapper json) {
        this.investigator = investigator;
        this.healthCheck = healthCheck;
        this.logSearch = logSearch;
        this.monitoring = monitoring;
        this.restock = restock;
        this.when = when;
        this.json = json;
    }

    @McpTool(name = "system_health", title = "How the system is doing now",
            description = "Which services are up, which alerts fire, and traffic, errors, speed and orders of the last "
                    + "5 minutes.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String health() {
        return json.writeValueAsString(healthCheck.now());
    }

    @McpTool(name = "investigate", title = "Explain what went wrong in a period",
            description = """
                    Start here for "why did checkout errors spike at 20:03?". Compares a period with the equally \
                    long one before it: failed and refused requests by endpoint, slow endpoints, services down or \
                    restarted, Redis, Kafka and database trouble, alerts, and warnings grouped by message with an \
                    example correlation ID for trace. likely_causes come from fixed rules, so check them against \
                    the times. A cause must begin before its effect. For a single time, ask for about 5 minutes on \
                    either side.""",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String investigate(
            @McpToolParam(description = "Start. " + When.FORMATS) String from,
            @McpToolParam(description = "End, in the same formats. 10 minutes after the start if left out",
                    required = false)
                    String to) {
        return json.writeValueAsString(investigator.investigate(when.period(from, to, DEFAULT_PERIOD)));
    }

    @McpTool(name = "trace", title = "Follow one request or order",
            description = """
                    Every log line about one correlation ID, order ID or reservation ID, from all services, oldest \
                    first. Follows the order to its reservation and back, so it also finds the requests before \
                    and after.""",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String trace(
            @McpToolParam(description = "The correlation, order or reservation ID") String id,
            @McpToolParam(description = "Start. 24 hours ago if left out. " + When.FORMATS, required = false)
                    String from) {
        // Logs of the current second count too.
        var now = when.now().plusSeconds(1);
        var start = from == null ? now.minus(DEFAULT_TRACE) : when.parse(from);
        return json.writeValueAsString(logSearch.trace(id, new Period(start, now)));
    }

    @McpTool(name = "search_logs", title = "Search the logs",
            description = "Log lines containing a text, oldest first. Services: edge, catalog, inventory, checkout, "
                    + "notifications, ops, postgres, kafka, redis.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String searchLogs(
            @McpToolParam(description = "Text to find, ignoring capitals. All lines if left out", required = false)
                    String text,
            @McpToolParam(description = "Only this service", required = false) String service,
            @McpToolParam(description = "Only WARN or ERROR lines of our own services", required = false)
                    String level,
            @McpToolParam(description = "Start. 15 minutes ago if left out. " + When.FORMATS, required = false)
                    String from,
            @McpToolParam(description = "End, in the same formats. Now if left out", required = false) String to,
            @McpToolParam(description = "At most this many lines, up to 200. 50 if left out", required = false)
                    Integer limit) {
        var period = when.period(from == null ? "15m ago" : from, to, null);
        int most = limit == null ? 50 : Math.clamp(limit, 1, 200);
        return json.writeValueAsString(logSearch.search(text, service, level, period, most));
    }

    @McpTool(name = "query_metrics", title = "Query the metrics",
            description = """
                    Runs one PromQL query. Useful metrics: \
                    http_server_requests_seconds_count and _bucket {service, uri, status}, \
                    flashsale_reservations_total {result}, flashsale_orders_total {status}, \
                    flashsale_refused_total {reason}, flashsale_stock_level {state}, flashsale_stock_oversold, \
                    flashsale_outbox_waiting, flashsale_outbox_oldest_seconds, \
                    flashsale_catalog_delay_seconds_bucket, flashsale_redis_working, flashsale_waiting_rooms_open, \
                    hikaricp_connections_pending, system_cpu_usage, \
                    caddy_http_request_duration_seconds_count {handler="request_body", code} for what buyers see, \
                    up, ALERTS. The service label is catalog-service, inventory-service, checkout-service, \
                    notification-worker or ops-service.""",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String queryMetrics(
            @McpToolParam(description = "The query, such as "
                    + "sum by (status) (rate(http_server_requests_seconds_count[1m]))")
                    String promql,
            @McpToolParam(description = "Start. Only the current value if left out. " + When.FORMATS, required = false)
                    String from,
            @McpToolParam(description = "End, in the same formats. Now if left out", required = false) String to) {
        var all = from == null ? monitoring.at(promql, when.now()) : graph(promql, when.period(from, to, null));
        var shown = all.stream().limit(MOST_SERIES).map(this::shown).toList();
        return json.writeValueAsString(new Metrics(all.size(), shown));
    }

    private List<Series> graph(String promql, Period period) {
        long seconds = Math.max(Period.SCRAPE.toSeconds(), period.length().toSeconds() / GRAPH_POINTS);
        return monitoring.range(promql, period, Duration.ofSeconds(seconds));
    }

    private Graph shown(Series series) {
        return new Graph(series.labels(), series.points().stream()
                .map(point -> List.<Object>of(when.show(point.at()), point.value())).toList());
    }

    @McpTool(name = "restock_suggestions", title = "What to restock first",
            description = "Products that run out soon or are sold out, from how fast they sold in the last hour while "
                    + "in stock, with a suggested quantity and the reason.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    String restockSuggestions(
            @McpToolParam(description = "Only this store", required = false) String store,
            @McpToolParam(description = "How many minutes the stock should last, up to 1440. 60 if left out",
                    required = false)
                    Integer minutes) {
        return json.writeValueAsString(
                restock.suggest(store, minutes == null ? 60 : Math.clamp(minutes, 1, 1440), MOST_SUGGESTIONS));
    }
}
