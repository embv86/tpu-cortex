package ru.tpu.cortex.gateway;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OrderReplicaSelectorTest {
    private final OrderReplica a = new OrderReplica("uid-a", URI.create("http://127.0.0.1:8081"));
    private final OrderReplica b = new OrderReplica("uid-b", URI.create("http://127.0.0.1:8082"));
    private final OrderReplica c = new OrderReplica("uid-c", URI.create("http://127.0.0.1:8083"));

    @Test
    void roundRobinCyclesAndUsesTheNewMembership() {
        var properties = new GatewayProperties(GatewayProperties.Mode.RR, List.of(c, a, b));
        var directory = new OrderReplicaDirectory(properties);
        var selector = new OrderReplicaSelector(directory, properties);
        assertThat(List.of(choose(selector), choose(selector), choose(selector), choose(selector)))
                .containsExactly(a, b, c, a);

        long generation = directory.snapshot().generation();
        directory.replace(List.of(a, b, c));
        assertThat(directory.snapshot().generation()).isEqualTo(generation);
        directory.replace(List.of(c, b));
        assertThat(directory.snapshot().generation()).isEqualTo(generation + 1);
        assertThat(List.of(choose(selector), choose(selector))).containsExactly(b, c);

        var moved = new OrderReplica(b.uid(), URI.create("http://127.0.0.1:9082"));
        directory.replace(List.of(moved, c));
        assertThat(directory.snapshot().generation()).isEqualTo(generation + 2);
        assertThat(choose(selector)).isEqualTo(moved);

        directory.replace(List.of());
        assertThat(selector.reserve()).isNull();
    }

    @Test
    void leastRequestUsesTwoDistinctCandidatesAndReleasesInFlightRequests() {
        var properties = new GatewayProperties(GatewayProperties.Mode.LEAST_REQUEST, List.of(a));
        var directory = new OrderReplicaDirectory(properties);
        var selector = new OrderReplicaSelector(directory, properties);
        try (var slowA = selector.reserve()) {
            assertThat(slowA.replica()).isEqualTo(a);
            directory.replace(List.of(a, b));
            for (int i = 0; i < 16; i++) {
                assertThat(choose(selector)).isEqualTo(b);
            }
        }

        directory.replace(List.of(b));
        try (var slowB = selector.reserve()) {
            assertThat(slowB.replica()).isEqualTo(b);
            directory.replace(List.of(a, b));
            assertThat(choose(selector)).isEqualTo(a);
        }
    }

    @Test
    void usesRoundRobinOnTheLatestGenerationBeforeDispatch() {
        var reads = new AtomicInteger();
        OrderReplicaDiscovery discovery = () -> reads.getAndIncrement() == 0
                ? new OrderReplicaDiscovery.Snapshot(1, List.of(a))
                : new OrderReplicaDiscovery.Snapshot(2, List.of(b, c));
        var selector = new OrderReplicaSelector(discovery,
                new GatewayProperties(GatewayProperties.Mode.LEAST_REQUEST, List.of()));

        try (var reservation = selector.reserve()) {
            assertThat(reservation.replica()).isEqualTo(b);
            assertThat(reservation.selectedBy()).isEqualTo(GatewayProperties.Mode.RR);
        }
    }

    private OrderReplica choose(OrderReplicaSelector selector) {
        try (var reservation = selector.reserve()) {
            return reservation.replica();
        }
    }
}
