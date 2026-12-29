package ru.tpu.cortex.gateway;

import java.util.concurrent.CompletableFuture;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "cortex.telemetry.kafka-enabled", havingValue = "true")
class KafkaCompletedTransport {
    static final String TOPIC = "cortex.telemetry.metrics";

    private final KafkaTemplate<String, byte[]> kafka;
    private final JsonMapper json;

    KafkaCompletedTransport(KafkaTemplate<String, byte[]> kafka, JsonMapper json) {
        this.kafka = kafka;
        this.json = json;
    }

    CompletableFuture<?> send(RequestCompleted event) {
        return kafka.send(TOPIC, event.messageKey(), json.writeValueAsBytes(event));
    }
}
