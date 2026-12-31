package ru.tpu.cortex.gateway;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "cortex.telemetry.measure-filter-work=true", "cortex.telemetry.run-id=cor60-http", "spring.cloud.gateway.server.webflux.httpclient.response-timeout=650ms"
})
@Import(OrderTelemetryHttpTest.CaptureConfiguration.class)
class OrderTelemetryHttpTest {
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";

    @Autowired
    private OrderReplicaDirectory directory;
    @Autowired
    private OrderCompletionWindows windows;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private Capture capture;
    @LocalServerPort
    private int port;

    private HttpServer server;

    @AfterEach
    void reset() {
        capture.delegate = ignored -> {};
        capture.events.clear();
        directory.replace(List.of());
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void recordsOneEventPerHttp5xxAndPreservesTraceAndSelectedUid() throws Exception {
        var timing = meters.timer("cortex.gateway.telemetry.filter.work");
        long priorCount = timing.count();
        var forwarded = new AtomicReference<String>();
        serve("order-5xx", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                forwarded.set(exchange.getRequestHeaders().getFirst("traceparent"));
                exchange.sendResponseHeaders(503, -1);
            }
        });
        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(order(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
        }

        var event = captured();
        assertThat(event.runId()).isEqualTo("cor60-http");
        assertThat(event.eventId()).matches("[0-9a-f-]{36}");
        assertThat(event.podUid()).isEqualTo("order-5xx");
        assertThat(event.traceId()).isEqualTo(TRACE_ID);
        assertThat(forwarded.get()).isEqualTo(TRACEPARENT);
        assertThat(event.mode()).isEqualTo("rr");
        assertThat(event.selectedBy()).isEqualTo("rr");
        assertThat(event.fallbackReason()).isNull();
        assertThat(event.status()).isEqualTo(503);
        assertThat(event.error()).isNull();
        assertThat(event.ttfbMs()).isBetween(0.0, event.durationMs());
        assertThat(event.failed()).isTrue();
        assertThat(timing.count()).isEqualTo(priorCount + 1);
        assertThat(timing.totalTime(TimeUnit.NANOSECONDS)).isPositive();
        assertNoMoreEvents();
    }

    @Test
    void keepsStatusAndTtfbNullWhenOrderTimesOutBeforeHeaders() throws Exception {
        var release = new CountDownLatch(1);
        serve("order-timeout", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                awaitRelease(release);
            }
        });
        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(order(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(504);
            var event = captured();
            assertThat(event.status()).isNull();
            assertThat(event.ttfbMs()).isNull();
            assertThat(event.durationMs()).isGreaterThan(0.0);
            assertThat(event.error()).isEqualTo("timeout");
            assertNoMoreEvents();
        } finally {
            release.countDown();
        }
    }

    @Test
    void measuresFirstWireByteEvenIfHeadersNeverComplete() throws Exception {
        try (var socket = new ServerSocket(0);
             var worker = Executors.newSingleThreadExecutor();
             var client = HttpClient.newHttpClient()) {
            socket.setSoTimeout(3000);
            directory.replace(List.of(new OrderReplica("order-partial-headers",
                    URI.create("http://127.0.0.1:" + socket.getLocalPort()))));
            var upstream = worker.submit(() -> {
                try (var connection = socket.accept()) {
                    connection.setSoTimeout(3000);
                    var request = new BufferedReader(new InputStreamReader(
                            connection.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = request.readLine()) != null && !line.isEmpty()) {
                        // Consume the request headers before writing an incomplete response head.
                    }
                    connection.getOutputStream().write("HTTP/1.1 2".getBytes(StandardCharsets.US_ASCII));
                    connection.getOutputStream().flush();
                    Thread.sleep(170);
                    return null;
                }
            });
            assertThat(client.send(order(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(502);
            upstream.get(2, TimeUnit.SECONDS);
        }
        var event = captured();
        assertThat(event.status()).isNull();
        assertThat(event.error()).isEqualTo("reset");
        assertThat(event.ttfbMs()).isNotNull();
        assertThat(event.durationMs() - event.ttfbMs()).isGreaterThan(100);
        assertNoMoreEvents();
    }

    @Test
    void keepsTheUpstreamStatusAndTtfbWhenTheBodyIsTruncated() throws Exception {
        serve("order-truncated", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 20);
                exchange.getResponseBody().write('x');
                exchange.getResponseBody().flush();
                // A 20-byte Content-Length followed by EOF after one byte is an incomplete response.
            }
        });
        try (var client = HttpClient.newHttpClient()) {
            try {
                client.send(order(), HttpResponse.BodyHandlers.ofString());
            } catch (IOException expected) {
                // The downstream connection can close after its status has already been committed.
            }
        }

        var event = captured();
        assertThat(event.status()).isEqualTo(200);
        assertThat(event.ttfbMs()).isBetween(0.0, event.durationMs());
        assertThat(event.error()).isEqualTo("reset");
        assertNoMoreEvents();
    }

    @Test
    void recordsCancellationWhileTheBodyIsStillStreaming() throws Exception {
        var release = new CountDownLatch(1);
        serve("order-cancelled", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('x');
                exchange.getResponseBody().flush();
                awaitRelease(release);
            }
        });
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(order(), HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(body.read()).isEqualTo('x');
            }
            var event = captured();
            assertThat(event.status()).isEqualTo(200);
            assertThat(event.ttfbMs()).isBetween(0.0, event.durationMs());
            assertThat(event.error()).isEqualTo("cancelled");
            assertNoMoreEvents();
        } finally {
            release.countDown();
        }
    }

    @Test
    void distinguishesConnectionFailureFromRejectionBeforeSelectingAPod() throws Exception {
        int unused;
        try (var socket = new ServerSocket(0)) {
            unused = socket.getLocalPort();
        }
        directory.replace(List.of(new OrderReplica("order-unreachable", URI.create("http://127.0.0.1:" + unused))));
        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(order(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(502);
            var event = captured();
            assertThat(event.status()).isNull();
            assertThat(event.ttfbMs()).isNull();
            assertThat(event.error()).isEqualTo("connect");

            directory.replace(List.of());
            var rejected = meters.counter("cortex.gateway.orders.rejected", "reason", "no_ready_endpoint");
            double before = rejected.count();
            assertThat(client.send(order(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
            assertThat(rejected.count()).isEqualTo(before + 1);
        }
        assertNoMoreEvents();
    }

    @Test
    void slowAndFailedDeliveryDoesNotChangeTheClientResponseOrLocalWindows() throws Exception {
        var first = new CompletableFuture<Void>();
        var deliveryStarted = new CountDownLatch(1);
        var failedDelivery = new CountDownLatch(1);
        var threadName = new AtomicReference<String>();
        serve("order-queue", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = "paid".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var testMeters = new SimpleMeterRegistry();
        try (var sender = new QueuedRequestCompletedSender(1, event -> {
                 if (deliveryStarted.getCount() != 0) {
                     threadName.set(Thread.currentThread().getName());
                     deliveryStarted.countDown();
                     return first;
                 }
                 failedDelivery.countDown();
                 return CompletableFuture.failedFuture(new IOException("broker unavailable"));
             }, testMeters);
             var client = HttpClient.newHttpClient()) {

            capture.delegate = sender::offer;
            assertPaid(client);
            var event1 = captured();
            assertThat(deliveryStarted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(threadName.get()).isEqualTo("request-completed-kafka");
            assertPaid(client);
            var event2 = captured();
            assertPaid(client);
            var event3 = captured();
            assertThat(List.of(event1.eventId(), event2.eventId(), event3.eventId())).doesNotHaveDuplicates();
            assertThat(List.of(event1, event2, event3)).allSatisfy(event -> {
                assertThat(event.status()).isEqualTo(200);
                assertThat(event.error()).isNull();
                assertThat(event.ttfbMs()).isBetween(0.0, event.durationMs());
            });
            assertThat(testMeters.get("cortex.gateway.telemetry.queue.depth").gauge().value()).isEqualTo(1);
            assertThat(testMeters.get("cortex.gateway.telemetry.lost").tag("reason", "queue_full").counter().count())
                    .isEqualTo(1);

            first.complete(null);
            assertThat(failedDelivery.await(2, TimeUnit.SECONDS)).isTrue();
            var lost = testMeters.get("cortex.gateway.telemetry.lost").tag("reason", "send_failed").counter();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (lost.count() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(lost.count()).isEqualTo(1);

            Instant nextTick = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
            assertThat(windows.summarize(nextTick, List.of("order-queue")).pods().get("order-queue")
                    .longWindow().count()).isEqualTo(3);
            assertNoMoreEvents();
        }
    }

    private void assertPaid(HttpClient client) throws Exception {
        var response = client.send(order(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("paid");
    }

    private void serve(String uid, HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/orders", handler);
        server.start();
        directory.replace(List.of(new OrderReplica(uid, URI.create("http://127.0.0.1:" + server.getAddress().getPort()))));
    }

    private HttpRequest order() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/orders"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("traceparent", TRACEPARENT)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
    }

    private RequestCompleted captured() throws InterruptedException {
        var event = capture.events.poll(4, TimeUnit.SECONDS);
        assertThat(event).isNotNull();
        return event;
    }

    private void assertNoMoreEvents() throws InterruptedException {
        assertThat(capture.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            release.await(6, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CaptureConfiguration {
        @Bean
        Capture captureEvents() {
            return new Capture();
        }
    }

    static final class Capture implements RequestCompletedSink {
        final LinkedBlockingQueue<RequestCompleted> events = new LinkedBlockingQueue<>();
        volatile Consumer<RequestCompleted> delegate = ignored -> {};

        @Override
        public void offer(RequestCompleted event) {
            delegate.accept(event);
            events.add(event);
        }
    }
}
