package ru.tpu.cortex.order;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.skyscreamer.jsonassert.JSONAssert.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"cortex.order.pod-uid=test-order-uid", "cortex.payment.timeout=500ms"})
class OrderHttpTest {
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final BlockingQueue<PaymentCall> calls = new LinkedBlockingQueue<>();
    private static HttpServer payment;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void paymentAddress(DynamicPropertyRegistry properties) throws IOException {
        payment = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        payment.createContext("/api/v1/payments", OrderHttpTest::replyToPayment);
        payment.start();
        properties.add("cortex.payment.base-url", () -> "http://127.0.0.1:" + payment.getAddress().getPort());
    }

    @AfterAll
    static void stopPayment() {
        payment.stop(0);
    }

    @ParameterizedTest
    @CsvSource({"success,200", "unavailable,502", "redirect,502", "wrong-order,502", "timeout,504", "body-timeout,504"})
    void sendsOnePaymentPost(String orderId, int expectedStatus) throws Exception {
        String body = """
                {"order_id":"%s","amount_minor":12500,"currency":"RUB"}
                """.formatted(orderId);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/orders"))
                .header("Content-Type", "application/json")
                .header("traceparent", TRACEPARENT)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> result;
        try (var client = HttpClient.newHttpClient()) {
            result = client.send(request, HttpResponse.BodyHandlers.ofString());
        }
        assertThat(result.statusCode()).isEqualTo(expectedStatus);
        if (expectedStatus == 200) {
            assertEquals("""
                    {"order_id":"success","status":"paid","order_pod_uid":"test-order-uid"}
                    """, result.body(), true);
        }

        assertThat(calls.poll(1, TimeUnit.SECONDS)).satisfies(call -> {
            assertThat(call).isNotNull();
            assertThat(call.method()).isEqualTo("POST");
            assertThat(call.traceparent()).isEqualTo(TRACEPARENT);
            assertEquals(body, call.body(), true);
        });
        assertThat(calls.poll(1200, TimeUnit.MILLISECONDS)).isNull();
    }

    private static void replyToPayment(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(new PaymentCall(exchange.getRequestMethod(),
                    exchange.getRequestHeaders().getFirst("traceparent"), body));

            if (body.contains("\"timeout\"") || body.contains("\"body-timeout\"")) {
                if (body.contains("\"body-timeout\"")) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                }
                try {
                    Thread.sleep(1200);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            if (body.contains("\"unavailable\"")) {
                exchange.getResponseHeaders().set("Retry-After", "0");
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            if (body.contains("\"redirect\"")) {
                exchange.getResponseHeaders().set("Location", "/api/v1/payments");
                exchange.sendResponseHeaders(307, -1);
                return;
            }

            String approvedId = body.contains("\"wrong-order\"") ? "different" : "success";
            byte[] response = """
                    {"order_id":"%s","status":"approved"}
                    """.formatted(approvedId).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private record PaymentCall(String method, String traceparent, String body) {}
}
