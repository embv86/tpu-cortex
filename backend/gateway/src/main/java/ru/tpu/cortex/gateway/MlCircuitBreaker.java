package ru.tpu.cortex.gateway;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
final class MlCircuitBreaker {
    private final CircuitBreaker circuit;
    private final Duration timeout;
    private final AtomicBoolean refreshing = new AtomicBoolean();

    @Autowired
    MlCircuitBreaker() {
        this(Duration.ofMillis(10), Duration.ofSeconds(5));
    }

    MlCircuitBreaker(Duration timeout, Duration openWait) {
        this.timeout = timeout;
        circuit = CircuitBreaker.of("ml-score", CircuitBreakerConfig.custom()
                .slidingWindowSize(3).minimumNumberOfCalls(3).failureRateThreshold(100)
                .waitDurationInOpenState(openWait).permittedNumberOfCallsInHalfOpenState(1).build());
    }

    // Only the background updater subscribes to this operation. Validation of the batch belongs inside it.
    <T> Mono<T> refresh(Supplier<Mono<T>> operation) {
        return Mono.defer(() -> {
            if (!refreshing.compareAndSet(false, true)) {
                return Mono.empty();
            }
            if (!circuit.tryAcquirePermission()) {
                refreshing.set(false);
                return Mono.empty();
            }

            long start = System.nanoTime();
            return Mono.defer(operation).timeout(timeout)
                    .switchIfEmpty(Mono.error(new IllegalStateException("Empty ML batch")))
                    .doOnSuccess(result -> {
                        circuit.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
                        refreshing.set(false);
                    })
                    .doOnError(error -> {
                        circuit.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, error);
                        refreshing.set(false);
                    })
                    .doOnCancel(() -> {
                        circuit.releasePermission();
                        refreshing.set(false);
                    });
        });
    }

    CircuitBreaker.State state() {
        return circuit.getState();
    }

    String fallbackReason() {
        return state() == CircuitBreaker.State.CLOSED ? "warmup" : "circuit_open";
    }
}
