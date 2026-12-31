package ru.tpu.cortex.gateway;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("cortex.gateway")
record GatewayProperties(Mode mode, List<OrderReplica> replicas) {
    GatewayProperties {
        replicas = replicas == null ? List.of() : List.copyOf(replicas);
    }

    enum Mode {
        RR, LEAST_REQUEST, ML
    }
}
