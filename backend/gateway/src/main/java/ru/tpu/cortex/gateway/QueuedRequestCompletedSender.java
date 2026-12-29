package ru.tpu.cortex.gateway;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

final class QueuedRequestCompletedSender implements RequestCompletedSink, AutoCloseable {
    private final ArrayBlockingQueue<RequestCompleted> queue;
    private final Counter dropped;
    private final Counter failed;
    private final Thread worker;

    QueuedRequestCompletedSender(int capacity, Function<RequestCompleted, CompletableFuture<?>> send,
                                 MeterRegistry meters) {
        queue = new ArrayBlockingQueue<>(capacity);
        dropped = meters.counter("cortex.gateway.telemetry.lost", "reason", "queue_full");
        failed = meters.counter("cortex.gateway.telemetry.lost", "reason", "send_failed");
        Gauge.builder("cortex.gateway.telemetry.queue.depth", queue, ArrayBlockingQueue::size).register(meters);
        worker = Thread.ofVirtual().name("request-completed-kafka").start(() -> sendLoop(send));
    }

    @Override
    public void offer(RequestCompleted event) {
        if (!queue.offer(event)) {
            dropped.increment();
        }
    }

    private void sendLoop(Function<RequestCompleted, CompletableFuture<?>> send) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                var event = queue.take();
                try {
                    // Submit another record only after this one completes, including a Kafka timeout.
                    send.apply(event).get();
                } catch (ExecutionException | RuntimeException error) {
                    failed.increment();
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        worker.interrupt();
    }
}
