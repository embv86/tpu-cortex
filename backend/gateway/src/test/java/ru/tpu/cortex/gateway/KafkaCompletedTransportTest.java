package ru.tpu.cortex.gateway;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.skyscreamer.jsonassert.JSONAssert.assertEquals;

class KafkaCompletedTransportTest {
    @Test
    @SuppressWarnings("unchecked")
    void sendsTheV1ContractAsUtf8BytesWithThePodKey() throws Exception {
        KafkaTemplate<String, byte[]> kafka = mock(KafkaTemplate.class);
        when(kafka.send(eq("cortex.telemetry.metrics"), eq("cortex-apps/order-service/uid"), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        var producer = new KafkaCompletedTransport(kafka, JsonMapper.builder().build());
        var event = OrderCompletionWindowsTest.event(
                "event-id", Instant.parse("2026-12-28T10:00:30Z"), 7.5, null, "timeout");

        producer.send(event).join();

        var body = ArgumentCaptor.forClass(byte[].class);
        verify(kafka).send(eq("cortex.telemetry.metrics"), eq("cortex-apps/order-service/uid"), body.capture());
        var json = new String(body.getValue(), StandardCharsets.UTF_8);
        assertEquals("""
                {"schema_version":1,"event_type":"RequestCompleted","event_id":"event-id","run_id":"run",
                 "finished_at":"2026-12-28T10:00:30Z","trace_id":"00112233445566778899aabbccddeeff",
                 "namespace":"cortex-apps","service":"order-service","pod_uid":"uid","route":"POST /api/v1/orders",
                 "mode":"rr","selected_by":"rr","fallback_reason":null,"ttfb_ms":null,"duration_ms":7.5,
                 "status":null,"error":"timeout"}
                """, json, true);
        assertThat(event.messageKey()).isEqualTo("cortex-apps/order-service/uid");
    }
}
