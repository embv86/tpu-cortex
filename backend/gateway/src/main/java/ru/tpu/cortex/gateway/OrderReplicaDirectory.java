package ru.tpu.cortex.gateway;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import org.springframework.stereotype.Component;

@Component
class OrderReplicaDirectory implements OrderReplicaDiscovery {
    private static final long FRESHNESS_NANOS = java.time.Duration.ofSeconds(30).toNanos();
    private final java.util.function.LongSupplier clock;
    private volatile State current = new State(new Snapshot(0, List.of()), null);

    private record State(Snapshot snapshot, Long confirmedAt) {}

    @org.springframework.beans.factory.annotation.Autowired
    OrderReplicaDirectory(GatewayProperties properties) {
        this(properties, System::nanoTime);
    }

    OrderReplicaDirectory(GatewayProperties properties, java.util.function.LongSupplier clock) {
        this.clock = clock;
        replace(properties.replicas());
    }

    @Override
    public Snapshot snapshot() {
        var state = current;
        return expired(state) ? expire() : state.snapshot();
    }

    private boolean expired(State state) {
        return state.confirmedAt() != null && clock.getAsLong() - state.confirmedAt() >= FRESHNESS_NANOS;
    }

    private synchronized Snapshot expire() {
        if (expired(current)) {
            publish(List.of(), null);
        }
        return current.snapshot();
    }

    synchronized void confirm(List<OrderReplica> replicas) {
        publish(replicas, clock.getAsLong());
    }

    synchronized void replace(List<OrderReplica> replicas) {
        publish(replicas, null);
    }

    private void publish(List<OrderReplica> replicas, Long confirmedAt) {
        // Publish a complete set atomically and keep RR order independent of discovery order.
        var sorted = replicas.stream().sorted(Comparator.comparing(OrderReplica::uid)).toList();
        var seen = new HashSet<String>();
        for (OrderReplica replica : sorted) {
            if (!seen.add(replica.uid())) {
                throw new IllegalArgumentException("Duplicate Order replica UID: " + replica.uid());
            }
        }
        var previous = current.snapshot();
        var snapshot = previous.replicas().equals(sorted)
                ? previous : new Snapshot(previous.generation() + 1, sorted);
        current = new State(snapshot, confirmedAt);
    }
}
