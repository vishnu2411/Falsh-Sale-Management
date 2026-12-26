package com.flashsale.ops;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads metrics from Prometheus and log lines from Loki. It can change nothing in either. */
@Component
class MonitoringClient {

    record Point(Instant at, double value) {
    }

    /** One line of a graph. */
    record Series(Map<String, String> labels, List<Point> points) {

        String label(String name, String otherwise) {
            return labels.getOrDefault(name, otherwise);
        }

        /** The service that Prometheus read this from, without the port. */
        String instance() {
            return label("instance", "?").replaceAll(":\\d+$", "");
        }

        /** What an alert is about. */
        String alertSubject() {
            return label("instance", label("service", ""));
        }

        /** Empty if there is no point within the period. */
        Optional<Point> highest(Period period) {
            return points.stream()
                    .filter(point -> !point.at().isBefore(period.from()) && point.at().isBefore(period.to()))
                    .max(Comparator.comparingDouble(Point::value));
        }
    }

    /** @param fields the parsed line, or an empty object if the program does not write JSON */
    record Line(Instant at, String service, String text, JsonNode fields) {

        String message() {
            // Our services write "message", Caddy writes "msg", and other programs write plain text.
            return fields.path("message").asString(fields.path("msg").asString(text));
        }

        String level() {
            return fields.path("log").path("level").asString(fields.path("level").asString("")).toUpperCase();
        }

        String correlationId() {
            return fields.path("correlation_id").asString("");
        }

        /** The message of the exception, or null if there was none. */
        String error() {
            return fields.path("error").path("message").asString(null);
        }
    }

    private final OpsProperties properties;
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();

    MonitoringClient(OpsProperties properties, JsonMapper json) {
        this.properties = properties;
        this.json = json;
    }

    List<Series> range(String promql, Period period, Duration step) {
        return series(get(properties.prometheusUrl() + "/api/v1/query_range", Map.of("query", promql,
                "start", period.from().toString(), "end", period.to().toString(),
                "step", step.toSeconds() + "s")), "values");
    }

    List<Series> at(String promql, Instant time) {
        return series(get(properties.prometheusUrl() + "/api/v1/query",
                Map.of("query", promql, "time", time.toString())),
                "value");
    }

    private static List<Series> series(JsonNode answer, String field) {
        var all = new ArrayList<Series>();
        for (var result : answer.path("data").path("result")) {
            var labels = new LinkedHashMap<String, String>();
            result.path("metric").properties()
                    .forEach(label -> labels.put(label.getKey(), label.getValue().asString()));
            var points = new ArrayList<Point>();
            if (field.equals("value")) {
                add(points, result.path(field));
            } else {
                result.path(field).forEach(point -> add(points, point));
            }
            if (!points.isEmpty()) {
                all.add(new Series(labels, points));
            }
        }
        return all;
    }

    /** Leaves out "not a number", which is how Prometheus says that there was nothing to divide by. */
    private static void add(List<Point> points, JsonNode point) {
        double value = Double.parseDouble(point.path(1).asString("NaN").replace("Inf", "Infinity"));
        if (!Double.isNaN(value)) {
            points.add(new Point(Instant.ofEpochMilli((long) (point.path(0).asDouble() * 1000)), value));
        }
    }

    /** The oldest lines first. */
    List<Line> logs(String logql, Period period, int limit) {
        var answer = get(properties.lokiUrl() + "/loki/api/v1/query_range", Map.of("query", logql,
                "start", nanos(period.from()), "end", nanos(period.to()),
                "limit", String.valueOf(limit), "direction", "forward"));
        var lines = new ArrayList<Line>();
        for (var stream : answer.path("data").path("result")) {
            var service = stream.path("stream").path("service").asString("");
            for (var value : stream.path("values")) {
                var at = Instant.ofEpochSecond(0, Long.parseLong(value.path(0).asString()));
                var text = value.path(1).asString().strip();
                lines.add(new Line(at, service, text, parse(text)));
            }
        }
        lines.sort(Comparator.comparing(Line::at));
        return lines;
    }

    private JsonNode parse(String text) {
        try {
            if (text.startsWith("{")) {
                return json.readTree(text);
            }
        } catch (JacksonException e) {
            // Not JSON after all.
        }
        return json.createObjectNode();
    }

    private static String nanos(Instant time) {
        return time.getEpochSecond() + "%09d".formatted(time.getNano());
    }

    private JsonNode get(String url, Map<String, String> parameters) {
        var query = parameters.entrySet().stream()
                .map(it -> it.getKey() + "=" + URLEncoder.encode(it.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        var request = HttpRequest.newBuilder(URI.create(url + "?" + query)).timeout(Duration.ofSeconds(15)).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalArgumentException("The query was refused: " + response.body().strip());
            }
            return json.readTree(response.body());
        } catch (IOException e) {
            throw new IllegalStateException("Monitoring does not answer at " + URI.create(url).getHost() + ": " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
