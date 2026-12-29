package ru.tpu.cortex.gateway;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class OrderWindowTicker {
    private final OrderCompletionWindows windows;
    private final OrderReplicaDiscovery discovery;
    private volatile Tick latest;

    OrderWindowTicker(OrderCompletionWindows windows, OrderReplicaDiscovery discovery, MeterRegistry meters) {
        this.windows = windows;
        this.discovery = discovery;
        Gauge.builder("cortex.gateway.windows.scoring.eligible", this,
                        ticker -> ticker.latest != null && ticker.latest.windows().eligibleForScoring() ? 1 : 0)
                .description("Whether the current Order windows have enough completions for scoring")
                .register(meters);
    }

    @Scheduled(cron = "* * * * * *", zone = "UTC")
    void tick() {
        var end = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var previous = latest;
        if (previous != null && !end.isAfter(previous.windows().windowEnd())) {
            return;
        }
        var candidates = discovery.snapshot();
        var snapshot = windows.summarize(end, candidates.replicas().stream().map(OrderReplica::uid).toList());
        latest = new Tick(previous == null ? 0 : previous.id() + 1, candidates.generation(), snapshot);
    }

    Tick latest() {
        return latest;
    }

    record Tick(long id, long generation, OrderCompletionWindows.Snapshot windows) {}
}
