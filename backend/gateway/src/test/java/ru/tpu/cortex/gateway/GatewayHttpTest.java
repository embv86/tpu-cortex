package ru.tpu.cortex.gateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.skyscreamer.jsonassert.JSONAssert.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.cloud.gateway.server.webflux.httpclient.response-timeout=650ms")
class GatewayHttpTest {
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String SELECTED_POD = "X-Cortex-Selected-Pod";
    private static final String ORDER_PATH = "/api/v1/orders";
    private static final String ORDER = """
            {"order_id":"demo","amount_minor":12500,"currency":"RUB"}
            """;

    private final List<HttpServer> servers = new ArrayList<>();
    private final ConcurrentLinkedQueue<Call> calls = new ConcurrentLinkedQueue<>();

    @Autowired
    private OrderReplicaDirectory directory;

    @LocalServerPort
    private int port;

    @AfterEach
    void stopReplicas() {
        directory.replace(List.of());
        servers.forEach(server -> server.stop(0));
    }

    @Test
    void proxiesRoundRobinToThreeDistinctOrderReplicas() throws Exception {
        directory.replace(List.of(replica("order-a", 200), replica("order-b", 200), replica("order-c", 200)));
        var selected = new ArrayList<String>();
        try (var client = HttpClient.newHttpClient()) {
            for (int i = 0; i < 4; i++) {
                var response = post(client, ORDER_PATH);
                assertThat(response.statusCode()).isEqualTo(200);
                var uid = response.headers().firstValue(SELECTED_POD).orElseThrow();
                selected.add(uid);
                assertEquals("""
                        {"order_id":"demo","status":"paid","order_pod_uid":"%s"}
                        """.formatted(uid), response.body(), true);
            }
        }
        assertThat(selected.subList(0, 3)).containsExactlyInAnyOrder("order-a", "order-b", "order-c");
        assertThat(selected.getLast()).isEqualTo(selected.getFirst());
        assertThat(calls).extracting(Call::uid).containsExactlyElementsOf(selected);
        for (Call call : calls) {
            assertThat(call.traceparent()).isEqualTo(TRACEPARENT);
            assertThat(call.clientSelectedPod()).isNull();
            assertEquals(ORDER, call.body(), true);
        }
    }

    @Test
    void rejectsUnknownRoutesAndReturns503ForAnEmptyDiscoverySnapshot() throws Exception {
        var unused = replica("unused", 200);
        directory.replace(List.of(unused));
        try (var client = HttpClient.newHttpClient()) {
            assertThat(post(client, "/api/v1/payments").statusCode()).isEqualTo(404);
            directory.replace(List.of());
            var response = post(client, ORDER_PATH);
            assertThat(response.statusCode()).isEqualTo(503);
            assertEquals("{\"reason\":\"no_ready_endpoint\"}", response.body(), true);
            assertThat(response.headers().firstValue(SELECTED_POD)).isEmpty();
        }
        assertThat(calls).isEmpty();
    }

    @Test
    void makesOnlyOneAttemptOnErrorsTimeoutAndClosedConnection() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            directory.replace(List.of(replica("http-error", 502)));
            assertThat(post(client, ORDER_PATH).statusCode()).isEqualTo(502);

            directory.replace(List.of(replica("slow", 504)));
            assertThat(post(client, ORDER_PATH).statusCode()).isEqualTo(504);

            directory.replace(List.of(replica("closed", 0)));
            assertThat(post(client, ORDER_PATH).statusCode()).isEqualTo(502);
        }
        assertThat(calls).extracting(Call::uid).containsExactly("http-error", "slow", "closed");
    }

    @Test
    void exposesHealthAndPrometheus() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var readiness = get(client, "/actuator/health/readiness");
            var liveness = get(client, "/actuator/health/liveness");
            assertThat(readiness.statusCode()).isEqualTo(200);
            assertThat(liveness.statusCode()).isEqualTo(200);
            var metrics = get(client, "/actuator/prometheus");
            assertThat(metrics.statusCode()).isEqualTo(200);
            assertThat(metrics.body()).contains("jvm_memory_used_bytes{");
        }
    }

    private OrderReplica replica(String uid, int status) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(ORDER_PATH, exchange -> reply(exchange, uid, status));
        server.start();
        servers.add(server);
        return new OrderReplica(uid, URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
    }

    private void reply(HttpExchange exchange, String uid, int status) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            calls.add(new Call(uid, headers.getFirst("traceparent"), headers.getFirst(SELECTED_POD),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            if (status == 0) {
                return;
            }
            if (status == 504) {
                try {
                    Thread.sleep(1100);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            // Even a conflicting upstream header must be replaced with the selected UID.
            exchange.getResponseHeaders().set(SELECTED_POD, "upstream-override");
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] body = """
                    {"order_id":"demo","status":"paid","order_pod_uid":"%s"}
                    """.formatted(uid).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private HttpResponse<String> post(HttpClient client, String path) throws IOException, InterruptedException {
        var request = request(path)
                .header("Content-Type", "application/json")
                .header("traceparent", TRACEPARENT)
                .header(SELECTED_POD, "client-override")
                .POST(HttpRequest.BodyPublishers.ofString(ORDER))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws IOException, InterruptedException {
        return client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5));
    }

    private record Call(String uid, String traceparent, String clientSelectedPod, String body) {}
}
