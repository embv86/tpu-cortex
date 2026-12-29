package ru.tpu.cortex.gateway;

interface RequestCompletedSink {
    // Implementations must return immediately without waiting for delivery.
    void offer(RequestCompleted event);
}
