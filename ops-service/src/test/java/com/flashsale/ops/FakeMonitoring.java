package com.flashsale.ops;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import tools.jackson.databind.json.JsonMapper;

/** Answers in the formats of Prometheus and Loki. The real ones are used when the whole system is tested. */
class FakeMonitoring {

    private static final JsonMapper JSON = JsonMapper.shared();
    /** What to answer to a query that contains the key. */
    final Map<String, List<Object>> answers = new ConcurrentHashMap<>();
    final ConcurrentLinkedQueue<String> queries = new ConcurrentLinkedQueue<>();
    final String url;

    FakeMonitoring() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            var query = Stream.of(exchange.getRequestURI().getRawQuery().split("&"))
                    .map(part -> URLDecoder.decode(part, StandardCharsets.UTF_8))
                    .filter(part -> part.startsWith("query=")).findFirst().orElseThrow().substring(6);
            queries.add(query);
            boolean broken = query.contains("broken");
            var result = answers.entrySet().stream().filter(answer -> query.contains(answer.getKey()))
                    .flatMap(answer -> answer.getValue().stream()).collect(Collectors.toList());
            var body = broken ? "parse error" : JSON.writeValueAsString(Map.of("data", Map.of("result", result)));
            exchange.sendResponseHeaders(broken ? 400 : 200, body.getBytes(StandardCharsets.UTF_8).length);
            exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        url = "http://localhost:" + server.getAddress().getPort();
    }

    /** @param points seconds since 1970 and values in turn */
    static Object series(Map<String, String> labels, double... points) {
        var values = new ArrayList<List<Object>>();
        for (int i = 0; i < points.length; i += 2) {
            values.add(List.of(points[i], String.valueOf(points[i + 1])));
        }
        return Map.of("metric", labels, "values", values, "value", values.getLast());
    }

    static Object line(String service, long second, String text) {
        return Map.of("stream", Map.of("service", service), "values", List.of(List.of(second + "000000000", text)));
    }

    static String json(String level, String message, String correlationId) {
        return JSON.writeValueAsString(Map.of("message", message, "log", Map.of("level", level),
                "correlation_id", correlationId));
    }
}
