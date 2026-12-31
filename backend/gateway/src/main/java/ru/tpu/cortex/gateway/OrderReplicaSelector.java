package ru.tpu.cortex.gateway;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Component;

@Component
class OrderReplicaSelector {
    private final OrderReplicaDiscovery discovery;
    private final GatewayProperties.Mode mode;
    private final MlCircuitBreaker mlCircuit;
    private final Map<String, Integer> inFlight = new HashMap<>();
    private long nextRoundRobin;

    OrderReplicaSelector(OrderReplicaDiscovery discovery, GatewayProperties properties) {
        this(discovery, properties, new MlCircuitBreaker());
    }

    @org.springframework.beans.factory.annotation.Autowired
    OrderReplicaSelector(OrderReplicaDiscovery discovery, GatewayProperties properties, MlCircuitBreaker mlCircuit) {
        this.mlCircuit = mlCircuit;
        this.discovery = discovery;
        mode = properties.mode();
    }

    synchronized Reservation reserve() {
        var snapshot = discovery.snapshot();
        if (snapshot.replicas().isEmpty()) {
            return null;
        }

        var selectedBy = mode == GatewayProperties.Mode.ML ? GatewayProperties.Mode.RR : mode;
        var selected = selectedBy == GatewayProperties.Mode.RR
                ? roundRobin(snapshot.replicas()) : leastRequest(snapshot.replicas());
        var latest = discovery.snapshot();
        if (snapshot.generation() != latest.generation()) {
            if (latest.replicas().isEmpty()) {
                return null;
            }
            selected = roundRobin(latest.replicas());
            selectedBy = GatewayProperties.Mode.RR;
        }
        inFlight.merge(selected.uid(), 1, Integer::sum);
        return new Reservation(selected, selectedBy, mode == GatewayProperties.Mode.ML ? mlCircuit.fallbackReason() : null);
    }

    private OrderReplica roundRobin(List<OrderReplica> replicas) {
        return replicas.get(Math.floorMod(nextRoundRobin++, replicas.size()));
    }

    private OrderReplica leastRequest(List<OrderReplica> replicas) {
        if (replicas.size() == 1) {
            return replicas.getFirst();
        }
        var random = ThreadLocalRandom.current();
        int first = random.nextInt(replicas.size());
        int second = random.nextInt(replicas.size() - 1);
        if (second >= first) {
            second++;
        }
        // The first candidate of each pair is random, including when their load ties.
        var a = replicas.get(first);
        var b = replicas.get(second);
        return inFlight.getOrDefault(a.uid(), 0) <= inFlight.getOrDefault(b.uid(), 0) ? a : b;
    }

    private synchronized void release(String uid) {
        int remaining = inFlight.get(uid) - 1;
        if (remaining == 0) {
            inFlight.remove(uid);
        } else {
            inFlight.put(uid, remaining);
        }
    }

    final class Reservation implements AutoCloseable {
        private final OrderReplica replica;

        private final GatewayProperties.Mode selectedBy;

        private final String fallbackReason;

        private Reservation(OrderReplica replica, GatewayProperties.Mode selectedBy, String fallbackReason) {
            this.fallbackReason = fallbackReason;
            this.replica = replica;
            this.selectedBy = selectedBy;
        }

        OrderReplica replica() {
            return replica;
        }

        GatewayProperties.Mode selectedBy() {
            return selectedBy;
        }

        String fallbackReason() {
            return fallbackReason;
        }

        @Override
        public void close() {
            release(replica.uid());
        }
    }
}
