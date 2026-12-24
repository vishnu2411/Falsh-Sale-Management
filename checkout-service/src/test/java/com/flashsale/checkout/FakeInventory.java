package com.flashsale.checkout;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/** Answers the one direct call that checkout makes to inventory. */
class FakeInventory {

    private final HttpServer server;
    private final Map<String, Integer> answers = new ConcurrentHashMap<>();

    FakeInventory() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 500);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/internal/reservations/", exchange -> {
            var id = exchange.getRequestURI().getPath().split("/")[3];
            var body = """
                    {"reservation_id":"%s","store_id":"s1","product_id":"p1","qty":2,"open":true}""".formatted(id)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answers.getOrDefault(id, 404), body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    String reservation(int answer) {
        var id = UUID.randomUUID().toString();
        answers.put(id, answer);
        return id;
    }
}
