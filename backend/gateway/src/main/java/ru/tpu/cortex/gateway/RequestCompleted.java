package ru.tpu.cortex.gateway;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.ALWAYS)
record RequestCompleted(
        @JsonProperty("schema_version") int schemaVersion,
        @JsonProperty("event_type") String eventType,
        @JsonProperty("event_id") String eventId,
        @JsonProperty("run_id") String runId,
        @JsonProperty("finished_at") @JsonFormat(shape = JsonFormat.Shape.STRING) Instant finishedAt,
        @JsonProperty("trace_id") String traceId,
        String namespace,
        String service,
        @JsonProperty("pod_uid") String podUid,
        String route,
        String mode,
        @JsonProperty("selected_by") String selectedBy,
        @JsonProperty("fallback_reason") String fallbackReason,
        @JsonProperty("ttfb_ms") Double ttfbMs,
        @JsonProperty("duration_ms") double durationMs,
        Integer status,
        String error) {

    String messageKey() {
        return namespace + "/" + service + "/" + podUid;
    }

    boolean failed() {
        return error != null || (status != null && status >= 500 && status < 600);
    }
}
