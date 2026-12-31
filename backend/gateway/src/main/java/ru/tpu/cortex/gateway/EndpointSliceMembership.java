package ru.tpu.cortex.gateway;

import java.net.URI;
import java.util.Map;
import java.util.TreeMap;
import java.util.List;

import tools.jackson.databind.JsonNode;

final class EndpointSliceMembership {
    private final String namespace;
    private final Map<String, JsonNode> slices = new TreeMap<>();

    EndpointSliceMembership(String namespace) {
        this.namespace = namespace;
    }

    void upsert(JsonNode slice) {
        slices.put(required(slice.path("metadata"), "name"), slice);
    }

    void remove(JsonNode slice) {
        slices.remove(required(slice.path("metadata"), "name"));
    }

    List<OrderReplica> candidates() {
        var candidates = new TreeMap<String, OrderReplica>();
        for (var slice : slices.values()) {
            var metadata = slice.path("metadata");
            if (!namespace.equals(metadata.path("namespace").asString(""))
                    || !"order-service".equals(metadata.path("labels").path("kubernetes.io/service-name").asString(""))) {
                continue;
            }
            String addressType = slice.path("addressType").asString("");
            if (!"IPv4".equals(addressType) && !"IPv6".equals(addressType)) {
                continue;
            }
            for (var port : slice.path("ports")) {
                int number = port.path("port").asInt(0);
                if (!"http".equals(port.path("name").asString(""))
                        || !"TCP".equals(port.path("protocol").asString("TCP")) || number < 1 || number > 65535) {
                    continue;
                }
                for (var endpoint : slice.path("endpoints")) {
                    var target = endpoint.path("targetRef");
                    var conditions = endpoint.path("conditions");
                    String uid = target.path("uid").asString("");
                    if (!conditions.path("ready").asBoolean(false) || conditions.path("terminating").asBoolean(false)
                            || !"Pod".equals(target.path("kind").asString("")) || uid.isBlank()
                            || !namespace.equals(target.path("namespace").asString(namespace))) {
                        continue;
                    }
                    for (var address : endpoint.path("addresses")) {
                        String ip = address.asString("");
                        String host = "IPv6".equals(addressType) && ip.matches("[0-9a-fA-F:]+") ? "[" + ip + "]"
                                : "IPv4".equals(addressType) && ip.matches("[0-9]+(\\.[0-9]+){3}") ? ip : null;
                        if (host != null) {
                            candidates.putIfAbsent(uid, new OrderReplica(uid, URI.create("http://" + host + ":" + number)));
                        }
                    }
                }
            }
        }
        return List.copyOf(candidates.values());
    }

    static String required(JsonNode node, String field) {
        String value = node.path(field).asString("");
        if (value.isBlank()) {
            throw new IllegalArgumentException("Missing EndpointSlice field " + field);
        }
        return value;
    }
}
