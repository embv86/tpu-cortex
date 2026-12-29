package ru.tpu.cortex.gateway;

import java.net.URI;
import java.util.Objects;

record OrderReplica(String uid, URI origin) {
    OrderReplica {
        if (uid == null || uid.isBlank()) {
            throw new IllegalArgumentException("Order replica UID is required");
        }
        Objects.requireNonNull(origin, "Order replica origin is required");
        if (!"http".equals(origin.getScheme()) || origin.getHost() == null
                || origin.getPort() < 1 || origin.getPort() > 65535
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                || origin.getRawFragment() != null
                || !(origin.getRawPath().isEmpty() || "/".equals(origin.getRawPath()))) {
            throw new IllegalArgumentException("Order replica origin must be http://host:port");
        }
    }
}
