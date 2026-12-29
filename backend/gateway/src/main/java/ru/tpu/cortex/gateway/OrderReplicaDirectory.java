package ru.tpu.cortex.gateway;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import org.springframework.stereotype.Component;

@Component
class OrderReplicaDirectory implements OrderReplicaDiscovery {
    private volatile Snapshot current = new Snapshot(0, List.of());

    OrderReplicaDirectory(GatewayProperties properties) {
        replace(properties.replicas());
    }

    @Override
    public Snapshot snapshot() {
        return current;
    }

    synchronized void replace(List<OrderReplica> replicas) {
        // Publish a complete set atomically and keep RR order independent of discovery order.
        var sorted = replicas.stream().sorted(Comparator.comparing(OrderReplica::uid)).toList();
        var seen = new HashSet<String>();
        for (OrderReplica replica : sorted) {
            if (!seen.add(replica.uid())) {
                throw new IllegalArgumentException("Duplicate Order replica UID: " + replica.uid());
            }
        }
        if (!current.replicas().equals(sorted)) {
            current = new Snapshot(current.generation() + 1, sorted);
        }
    }
}
