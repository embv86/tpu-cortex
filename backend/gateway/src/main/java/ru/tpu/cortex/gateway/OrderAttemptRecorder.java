package ru.tpu.cortex.gateway;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class OrderAttemptRecorder {
    private static final Pattern TRACEPARENT =
            Pattern.compile("(?!ff)[0-9a-f]{2}-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}");

    private final String runId;
    private final String namespace;
    private final String mode;
    private final OrderCompletionWindows windows;
    private final List<RequestCompletedSink> sinks;
    private final Counter noEndpoint;
    private final Counter completed;
    private final Timer filterWork;

    OrderAttemptRecorder(@Value("${cortex.telemetry.run-id}") String runId,
                         @Value("${cortex.telemetry.namespace}") String namespace,
                         @Value("${cortex.telemetry.measure-filter-work:false}") boolean measureFilterWork,
                         GatewayProperties gateway, OrderCompletionWindows windows,
                         List<RequestCompletedSink> sinks, MeterRegistry meters) {
        if (runId.isBlank() || namespace.isBlank()) {
            throw new IllegalArgumentException("Telemetry run ID and namespace are required");
        }
        this.runId = runId;
        this.namespace = namespace;
        mode = gateway.mode().name().toLowerCase(Locale.ROOT);
        this.windows = windows;
        this.sinks = sinks;
        completed = meters.counter("cortex.gateway.telemetry.completed");
        filterWork = measureFilterWork ? Timer.builder("cortex.gateway.telemetry.filter.work")
                .description("Synchronous telemetry work per dispatched Order attempt, excluding network waits")
                .publishPercentiles(0.95, 0.99).register(meters) : null;
        noEndpoint = meters.counter("cortex.gateway.orders.rejected", "reason", "no_ready_endpoint");
    }

    void rejected() {
        noEndpoint.increment();
    }

    Attempt start(OrderReplicaSelector.Reservation selection, String traceparent) {
        long measurement = filterWork == null ? 0 : System.nanoTime();
        var trace = Trace.from(traceparent);
        var attempt = new Attempt(selection.replica().uid(), selection.selectedBy().name().toLowerCase(Locale.ROOT), selection.fallbackReason(), trace);
        attempt.addWork(measurement);
        return attempt;
    }

    final class Attempt {
        private final long started = System.nanoTime();
        private final String uid;
        private final String selectedBy;
        private final String fallbackReason;
        private final Trace trace;
        private final AtomicLong workNanos = filterWork == null ? null : new AtomicLong();
        private Double ttfb;
        private Integer status;
        private boolean finished;

        private Attempt(String uid, String selectedBy, String fallbackReason, Trace trace) {
            this.uid = uid;
            this.selectedBy = selectedBy;
            this.fallbackReason = fallbackReason;
            this.trace = trace;
        }

        String traceparent() {
            return trace.parent();
        }

        long startMeasuringWork() {
            return workNanos == null ? 0 : System.nanoTime();
        }

        void addWork(long start) {
            if (workNanos != null) {
                workNanos.addAndGet(System.nanoTime() - start);
            }
        }

        synchronized void firstByte() {
            long measurement = startMeasuringWork();
            if (!finished && ttfb == null) {
                ttfb = elapsedMs();
                addWork(measurement);
            }
        }

        synchronized void headers(int status) {
            long measurement = startMeasuringWork();
            if (!finished) {
                this.status = status;
                addWork(measurement);
            }
        }

        void finish(String error) {
            long measurement = startMeasuringWork();
            RequestCompleted event;
            synchronized (this) {
                if (finished) {
                    return;
                }
                finished = true;
                event = new RequestCompleted(1, "RequestCompleted", UUID.randomUUID().toString(), runId,
                        Instant.now(), trace.id(), namespace, "order-service", uid, "POST /api/v1/orders",
                        mode, selectedBy, fallbackReason, ttfb, elapsedMs(), status, error);
            }
            windows.record(event);
            completed.increment();
            sinks.forEach(sink -> sink.offer(event));
            if (filterWork != null) {
                addWork(measurement);
                filterWork.record(workNanos.get(), TimeUnit.NANOSECONDS);
            }
        }

        private double elapsedMs() {
            return (System.nanoTime() - started) / 1_000_000.0;
        }
    }

    static String errorKind(Throwable error) {
        boolean connect = false;
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof SocketTimeoutException
                    || cause instanceof ConnectTimeoutException || cause instanceof ReadTimeoutException
                    || cause instanceof org.springframework.cloud.gateway.support.TimeoutException) {
                return "timeout";
            }
            if (cause instanceof ConnectException || cause instanceof NoRouteToHostException
                    || cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) {
                connect = true;
            }
        }
        return connect ? "connect" : "reset";
    }

    private record Trace(String id, String parent) {
        static Trace from(String parent) {
            if (parent != null) {
                var match = TRACEPARENT.matcher(parent);
                if (match.matches() && !match.group(1).equals("0".repeat(32)) && !match.group(2).equals("0".repeat(16))) {
                    return new Trace(match.group(1), parent);
                }
            }
            var id = UUID.randomUUID().toString().replace("-", "");
            var span = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            return new Trace(id, "00-" + id + "-" + span + "-00");
        }
    }
}
