package ru.tpu.cortex.gateway;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

@Component
class OrderCompletionWindows {
    private static final int SHORT_SECONDS = 5;
    private static final int LONG_SECONDS = 30;
    private static final int MIN_LONG_COUNT = 10;

    private final Map<String, Sample> completions = new ConcurrentHashMap<>();

    void record(RequestCompleted event) {
        completions.putIfAbsent(event.eventId(),
                new Sample(event.podUid(), event.finishedAt(), event.durationMs(), event.failed()));
    }

    Snapshot summarize(Instant end, List<String> candidateUids) {
        var startLong = end.minusSeconds(LONG_SECONDS);
        var startShort = end.minusSeconds(SHORT_SECONDS);
        var candidates = new HashMap<String, PodSamples>();
        candidateUids.forEach(uid -> candidates.put(uid, new PodSamples()));

        completions.forEach((id, sample) -> {
            if (sample.finishedAt().isBefore(startLong)) {
                completions.remove(id, sample);
            } else if (sample.finishedAt().isBefore(end)) {
                var pod = candidates.get(sample.uid());
                if (pod != null) {
                    pod.longWindow.add(sample);
                    if (!sample.finishedAt().isBefore(startShort)) {
                        pod.shortWindow.add(sample);
                    }
                }
            }
        });

        var pods = new HashMap<String, PodWindows>();
        candidates.forEach((uid, pod) -> pods.put(uid,
                new PodWindows(pod.shortWindow.summarize(SHORT_SECONDS), pod.longWindow.summarize(LONG_SECONDS))));
        return new Snapshot(end, Map.copyOf(pods));
    }

    record Snapshot(Instant windowEnd, Map<String, PodWindows> pods) {
        boolean insufficientData() {
            return pods.values().stream().anyMatch(pod -> pod.longWindow().count() < MIN_LONG_COUNT);
        }

        boolean eligibleForScoring() {
            return !pods.isEmpty() && !insufficientData();
        }
    }

    record PodWindows(Statistics shortWindow, Statistics longWindow) {}

    record Statistics(int count, double rps, Double meanMs, Double p95Ms, Double errorRate) {}

    private record Sample(String uid, Instant finishedAt, double durationMs, boolean failed) {}

    private static final class PodSamples {
        private final WindowSamples shortWindow = new WindowSamples();
        private final WindowSamples longWindow = new WindowSamples();
    }

    private static final class WindowSamples {
        private final List<Double> durations = new ArrayList<>();
        private double totalMs;
        private int failures;

        void add(Sample sample) {
            durations.add(sample.durationMs());
            totalMs += sample.durationMs();
            if (sample.failed()) {
                failures++;
            }
        }

        Statistics summarize(int seconds) {
            int count = durations.size();
            if (count == 0) {
                return new Statistics(0, 0, null, null, null);
            }
            durations.sort(Double::compare);
            int p95Index = (int) ((95L * count + 99) / 100) - 1;
            return new Statistics(count, (double) count / seconds, totalMs / count,
                    durations.get(p95Index), (double) failures / count);
        }
    }
}
