package ru.mephi.converter;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * API-тест: поднимает HTTP-сервер приложения на случайном порту и
 * проверяет реальные HTTP-запросы к /convert и /health.
 */
class ConvertApiTest {

    private static ConvertApi api;
    private static final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void startServer() throws IOException {
        api = new ConvertApi(0); // порт 0 — свободный порт от ОС
        api.start();
    }

    @AfterAll
    static void stopServer() {
        api.stop();
    }

    private static HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + api.getPort() + path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void healthEndpointReturnsOk() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/health");
        assertEquals(200, response.statusCode());
        assertEquals("OK", response.body());
    }

    @Test
    void convertCelsiusToFahrenheit() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/convert?value=100&from=C&to=F");
        assertEquals(200, response.statusCode());
        assertEquals("100.00 C = 212.00 F", response.body());
    }

    @Test
    void convertKelvinToCelsius() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/convert?value=300&from=K&to=C");
        assertEquals(200, response.statusCode());
        assertEquals("300.00 K = 26.85 C", response.body());
    }

    @Test
    void invalidValueReturns400() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/convert?value=abc&from=C&to=F");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("Invalid number"));
    }

    @Test
    void unknownScaleReturns400() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/convert?value=1&from=X&to=F");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("Unknown scale"));
    }

    @Test
    void missingParametersReturns400() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/convert?value=1");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("Missing parameters"));
    }
}
