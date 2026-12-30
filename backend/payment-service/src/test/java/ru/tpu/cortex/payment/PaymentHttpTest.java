package ru.tpu.cortex.payment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.skyscreamer.jsonassert.JSONAssert.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentHttpTest {
    @LocalServerPort
    private int port;

    @Test
    void approvesOrder() throws Exception {
        var response = post("""
                {"order_id":"test-000042","amount_minor":12500,"currency":"RUB"}
                """);
        assertThat(response.statusCode()).isEqualTo(201);
        assertEquals("""
                {"order_id":"test-000042","status":"approved"}
                """, response.body(), true);
    }

    @Test
    void rejectsAnOrderWithoutAmount() throws Exception {
        var response = post("""
                {"order_id":"test-000042","currency":"RUB"}
                """);
        assertThat(response.statusCode()).isEqualTo(400);
    }

    private HttpResponse<String> post(String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/payments"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
