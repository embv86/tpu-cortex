package ru.tpu.cortex.gateway;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class EndpointSliceDiscoveryTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void filtersAndDeduplicatesEndpointSlices() {
        var m = new EndpointSliceMembership("cortex-apps");
        m.upsert(json.readTree(slice("a", endpoint("a", true, false) + ","
                + endpoint("b", false, false) + "," + endpoint("c", true, true))));
        m.upsert(json.readTree(slice("b", endpoint("a", true, false) + "," + endpoint("d", true, false))));
        m.upsert(json.readTree(slice("other", endpoint("e", true, false)).replace("order-service", "other")));
        assertThat(m.candidates()).extracting(OrderReplica::uid).containsExactly("a", "d");
        m.remove(json.readTree(slice("b", "")));
        assertThat(m.candidates()).extracting(OrderReplica::uid).containsExactly("a");
    }

    @Test
    void expiresAtThirtySecondsAndPublishesNewGeneration() {
        var monotonic = new AtomicLong();
        var d = new OrderReplicaDirectory(new GatewayProperties(GatewayProperties.Mode.RR, List.of()), monotonic::get);
        var members = List.of(new OrderReplica("uid", URI.create("http://127.0.0.1:8081")));
        d.confirm(members);
        long generation = d.snapshot().generation();
        monotonic.set(Duration.ofSeconds(30).toNanos() - 1);
        assertThat(d.snapshot().replicas()).containsExactlyElementsOf(members);
        monotonic.incrementAndGet();
        assertThat(d.snapshot().replicas()).isEmpty();
        assertThat(d.snapshot().generation()).isEqualTo(generation + 1);
        d.confirm(members);
        assertThat(d.snapshot().generation()).isEqualTo(generation + 2);
    }

    @Test
    void listsThenWatchesFromResourceVersionAndRelistsAfterDisconnect(@TempDir Path temp) throws Exception {
        var d = new OrderReplicaDirectory(new GatewayProperties(GatewayProperties.Mode.RR, List.of()));
        var token = Files.writeString(temp.resolve("token"), "fixture");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var lists = new AtomicInteger();
        var watchCalls = new AtomicInteger();
        var watching = new CountDownLatch(1);
        var allowDisconnect = new CountDownLatch(1);
        var relisted = new CountDownLatch(1);
        server.createContext("/apis/discovery.k8s.io/v1/namespaces/cortex-apps/endpointslices", exchange -> {
            try (exchange) {
                String query = exchange.getRequestURI().getQuery();
                if (!query.contains("watch=true")) {
                    int n = lists.incrementAndGet();
                    String body = "{\"metadata\":{\"resourceVersion\":\"" + n
                            + "\"},\"items\":[" + slice("a", endpoint(n == 1 ? "first" : "relisted", true, false)) + "]}";
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } else if (watchCalls.incrementAndGet() == 1) {
                    assertThat(query).contains("resourceVersion=1", "kubernetes.io/service-name=order-service");
                    assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer fixture");
                    exchange.sendResponseHeaders(200, 0);
                    String event = "{\"type\":\"MODIFIED\",\"object\":" + json.readTree(slice("a", endpoint("watched", true, false))).toString() + "}\n";
                    exchange.getResponseBody().write(event.getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    watching.countDown();
                    await(allowDisconnect);
                } else {
                    relisted.countDown();
                    exchange.sendResponseHeaders(410, -1);
                }
            }
        });
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            var worker = new KubernetesOrderDiscovery(d, json, "cortex-apps",
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), client, token);
            worker.start();
            try {
                assertThat(watching.await(4, TimeUnit.SECONDS)).isTrue();
                awaitUid(d, "watched");
                allowDisconnect.countDown();
                assertThat(relisted.await(4, TimeUnit.SECONDS)).isTrue();
                awaitUid(d, "relisted");
                assertThat(lists.get()).isGreaterThanOrEqualTo(2);
            } finally {
                allowDisconnect.countDown();
                worker.stop();
            }
        } finally {
            server.stop(0);
        }
    }

    private static void awaitUid(OrderReplicaDirectory directory, String uid) throws InterruptedException {
        var wanted = List.of(uid);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < end) {
            if (directory.snapshot().replicas().stream().map(OrderReplica::uid).toList().equals(wanted)) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(directory.snapshot().replicas()).extracting(OrderReplica::uid).containsExactly(uid);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private static String slice(String name, String endpoints) {
        return """
                {"metadata":{"name":"%s","namespace":"cortex-apps","labels":{"kubernetes.io/service-name":"order-service"}},
                "addressType":"IPv4","ports":[{"name":"http","port":8081,"protocol":"TCP"}],"endpoints":[%s]}
                """.formatted(name, endpoints);
    }

    private static String endpoint(String uid, boolean ready, boolean terminating) {
        return """
                {"addresses":["10.0.0.1"],"conditions":{"ready":%b,"terminating":%b},"targetRef":{"kind":"Pod","uid":"%s"}}
                """.formatted(ready, terminating, uid);
    }
}
