package ru.tpu.cortex.gateway;

import java.util.List;

interface OrderReplicaDiscovery {
    // Return the last confirmed, immutable set of usable Order replicas from local memory.
    Snapshot snapshot();

    record Snapshot(long generation, List<OrderReplica> replicas) {
        public Snapshot {
            replicas = List.copyOf(replicas);
        }
    }
}
