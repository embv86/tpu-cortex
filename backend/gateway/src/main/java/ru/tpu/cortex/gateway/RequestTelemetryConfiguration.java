package ru.tpu.cortex.gateway;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class RequestTelemetryConfiguration {
    @Bean
    @ConditionalOnProperty(name = "cortex.telemetry.kafka-enabled", havingValue = "true")
    QueuedRequestCompletedSender requestCompletedSender(
            @Value("${cortex.telemetry.queue-capacity}") int capacity,
            KafkaCompletedTransport transport, MeterRegistry meters) {
        return new QueuedRequestCompletedSender(capacity, transport::send, meters);
    }
}
