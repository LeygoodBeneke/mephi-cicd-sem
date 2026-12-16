package ru.mephi.converter;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executors;

/**
 * HTTP API конвертера температур на встроенном в JDK сервере
 * (com.sun.net.httpserver), внешние зависимости не требуются.
 *
 * GET /health          -> 200 "OK"
 * GET /convert?value=100&from=C&to=F -> 200 "100.00 C = 212.00 F"
 */
public final class ConvertApi {

    private final HttpServer server;

    public ConvertApi(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/health", this::handleHealth);
        server.createContext("/convert", this::handleConvert);
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        send(exchange, 200, "OK");
    }

    private void handleConvert(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "Method not allowed, use GET");
            return;
        }
        var query = parseQuery(exchange.getRequestURI().getRawQuery());
        String valueStr = query.get("value");
        String from = query.get("from");
        String to = query.get("to");
        if (valueStr == null || from == null || to == null) {
            send(exchange, 400, "Missing parameters: value, from, to are required");
            return;
        }
        try {
            double value = Double.parseDouble(valueStr);
            double result = TemperatureConverter.convert(value, from, to);
            send(exchange, 200, String.format(Locale.ROOT, "%.2f %s = %.2f %s",
                    value, from.toUpperCase(Locale.ROOT), result, to.toUpperCase(Locale.ROOT)));
        } catch (NumberFormatException e) {
            send(exchange, 400, "Invalid number: " + valueStr);
        } catch (IllegalArgumentException e) {
            send(exchange, 400, e.getMessage());
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static java.util.Map<String, String> parseQuery(String rawQuery) {
        java.util.Map<String, String> params = new java.util.HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                params.put(java.net.URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return params;
    }
}
