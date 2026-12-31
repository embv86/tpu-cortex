package ru.tpu.cortex.gateway;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MlCircuitBreakerTest {
    @Test
    void isolatesTheOrderPolicyAndProbesExactlyOnceAfterFiveSeconds() throws Exception {
        var response = new AtomicInteger(503);
        var malformed = new AtomicBoolean();
        var calls = new AtomicInteger();
        var probeSeen = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/score", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                if (calls.incrementAndGet() == 6) {
                    probeSeen.countDown();
                    try {
                        release.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    }
                }
                byte[] bytes = (malformed.getAndSet(false) ? "{broken" : "{}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(response.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();

        var breaker = new MlCircuitBreaker(Duration.ofSeconds(3), Duration.ofSeconds(5));
        var props = new GatewayProperties(GatewayProperties.Mode.ML, List.of(
                new OrderReplica("a", URI.create("http://127.0.0.1:8081")),
                new OrderReplica("b", URI.create("http://127.0.0.1:8181"))));
        var selector = new OrderReplicaSelector(new OrderReplicaDirectory(props), props, breaker);
        var client = WebClient.create("http://127.0.0.1:" + server.getAddress().getPort());
        java.util.function.Supplier<reactor.core.publisher.Mono<String>> batch =
                () -> client.post().uri("/api/v1/score").bodyValue("{}").retrieve().bodyToMono(tools.jackson.databind.JsonNode.class).map(tools.jackson.databind.JsonNode::toString);
        try {
            fail(breaker, batch);
            response.set(200);
            assertThat(breaker.refresh(batch).block()).isEqualTo("{}");
            malformed.set(true);
            assertThatThrownBy(() -> breaker.refresh(batch).block())
                    .isInstanceOf(org.springframework.core.codec.DecodingException.class);
            response.set(503);
            fail(breaker, batch);
            assertThat(breaker.state()).isEqualTo(State.CLOSED);
            fail(breaker, batch);
            assertThat(breaker.state()).isEqualTo(State.OPEN);
            assertThat(breaker.refresh(batch).block()).isNull();
            try (var a = selector.reserve(); var b = selector.reserve()) {
                assertThat(List.of(a.replica().uid(), b.replica().uid())).containsExactly("a", "b");
                assertThat(a.selectedBy()).isEqualTo(GatewayProperties.Mode.RR);
                assertThat(a.fallbackReason()).isEqualTo("circuit_open");
            }
            assertThat(calls.get()).isEqualTo(5);

            Thread.sleep(5100);
            var failedProbe = breaker.refresh(batch).toFuture();
            assertThat(probeSeen.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
            assertThat(breaker.refresh(batch).block()).isNull();
            assertThat(calls.get()).isEqualTo(6);
            release.countDown();
            assertThatThrownBy(failedProbe::join).hasCauseInstanceOf(WebClientResponseException.class);
            assertThat(breaker.state()).isEqualTo(State.OPEN);

            Thread.sleep(5100);
            response.set(200);
            assertThat(breaker.refresh(batch).block()).isEqualTo("{}");
            assertThat(breaker.state()).isEqualTo(State.CLOSED);
            assertThat(calls.get()).isEqualTo(7);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void countsATimedOutBatchAsAFailure() {
        var breaker = new MlCircuitBreaker(Duration.ofMillis(10), Duration.ofSeconds(5));
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> breaker.refresh(() -> reactor.core.publisher.Mono.never()).block())
                    .hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class);
        }
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    private static void fail(MlCircuitBreaker breaker,
                             java.util.function.Supplier<reactor.core.publisher.Mono<String>> batch) {
        assertThatThrownBy(() -> breaker.refresh(batch).block()).isInstanceOf(WebClientResponseException.class);
    }
}
