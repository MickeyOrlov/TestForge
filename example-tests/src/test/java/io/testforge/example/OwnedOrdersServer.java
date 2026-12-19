package io.testforge.example;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The API of {@code security/orders-linked.openapi.json}: an order belongs to the owner, and its price is
 * protected. The broken one lets anybody read an order, and answers 403 to a price change it makes anyway.
 * Shared by the business-security example and by the one that reproduces it from a test model.
 */
final class OwnedOrdersServer implements AutoCloseable {

    /** Each request as it arrived: {@code owner POST}, {@code other GET}. */
    final List<String> calls = new CopyOnWriteArrayList<>();
    /** Every order ever created. */
    final List<String> ids = new CopyOnWriteArrayList<>();
    /** The orders that exist now, with their prices. */
    final Map<String, Integer> orders = new ConcurrentHashMap<>();

    private final String ownerToken;
    private final boolean broken;
    private final HttpServer server;

    OwnedOrdersServer(String ownerToken, boolean broken) throws IOException {
        this.ownerToken = ownerToken;
        this.broken = broken;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/orders", this::answer);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void answer(HttpExchange exchange) throws IOException {
        boolean owner = ("Bearer " + ownerToken).equals(exchange.getRequestHeaders().getFirst("Authorization"));
        String method = exchange.getRequestMethod();
        calls.add((owner ? "owner " : "other ") + method);
        String path = exchange.getRequestURI().getPath();
        String id = path.substring(path.lastIndexOf('/') + 1);
        int status = 200;
        String body = "{}";
        if (method.equals("POST") && path.equals("/orders")) {
            id = UUID.randomUUID().toString();
            ids.add(id);
            orders.put(id, 50);
            status = 201;
            body = order(id);
        } else if (!orders.containsKey(id)) {
            status = 404;
        } else {
            switch (method) {
                case "GET" -> {
                    if (owner || broken) {
                        body = order(id);
                    } else {
                        status = 403;
                    }
                }
                case "PATCH" -> {
                    status = 403;
                    if (broken) {
                        orders.put(id, 0);
                    }
                }
                case "DELETE" -> {
                    orders.remove(id);
                    status = 204;
                }
                default -> status = 405;
            }
        }
        exchange.getRequestBody().readAllBytes();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
        if (status != 204) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private String order(String id) {
        return "{\"id\":\"" + id + "\",\"price\":" + orders.get(id) + "}";
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
