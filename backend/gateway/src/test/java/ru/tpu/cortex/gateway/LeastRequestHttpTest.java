package ru.tpu.cortex.gateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "cortex.gateway.mode=least_request")
class LeastRequestHttpTest {
    @Autowired
    private OrderReplicaDirectory directory;

    @LocalServerPort
    private int port;

    @Test
    void routesToIdleReplicaWhileAnotherIsStillWritingItsResponse() throws Exception {
        var startedResponse = new CountDownLatch(1);
        var finishResponse = new CountDownLatch(1);
        var slowServer = start(exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                var stream = exchange.getResponseBody();
                stream.write("first".getBytes(StandardCharsets.UTF_8));
                stream.flush();
                startedResponse.countDown();
                try {
                    if (finishResponse.await(8, TimeUnit.SECONDS)) {
                        stream.write(" response".getBytes(StandardCharsets.UTF_8));
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        var idleServer = start(exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            }
        });

        try (var client = HttpClient.newHttpClient()) {
            var slow = replica("busy", slowServer);
            var idle = replica("idle", idleServer);
            directory.replace(List.of(slow));
            var slowCall = client.sendAsync(order(), HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(startedResponse.await(4, TimeUnit.SECONDS)).isTrue();
                directory.replace(List.of(slow, idle));

                for (int i = 0; i < 3; i++) {
                    var result = client.send(order(), HttpResponse.BodyHandlers.ofString());
                    assertThat(result.statusCode()).isEqualTo(200);
                    assertThat(result.headers().firstValue("X-Cortex-Selected-Pod")).hasValue("idle");
                }
                assertThat(slowCall).isNotDone();
            } finally {
                finishResponse.countDown();
            }
            var slowResult = slowCall.get(4, TimeUnit.SECONDS);
            assertThat(slowResult.headers().firstValue("X-Cortex-Selected-Pod")).hasValue("busy");
            assertThat(slowResult.body()).isEqualTo("first response");
        } finally {
            directory.replace(List.of());
            slowServer.stop(0);
            idleServer.stop(0);
        }
    }

    private static HttpServer start(HttpHandler handler) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/orders", handler);
        server.start();
        return server;
    }

    private static OrderReplica replica(String uid, HttpServer server) {
        return new OrderReplica(uid, URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
    }

    private HttpRequest order() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/orders"))
                .timeout(Duration.ofSeconds(6))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
    }
}
