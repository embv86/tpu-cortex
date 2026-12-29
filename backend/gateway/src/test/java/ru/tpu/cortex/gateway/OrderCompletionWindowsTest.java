package ru.tpu.cortex.gateway;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class OrderCompletionWindowsTest {
    private static final Instant END = Instant.parse("2026-12-28T10:00:30Z");

    @Test
    void matchesTheMlReferenceAtEveryTick() throws Exception {
        var mapper = JsonMapper.builder().build();
        try (var resource = getClass().getResourceAsStream("/cor80.json")) {
            var fixture = mapper.readTree(resource);
            var windows = new OrderCompletionWindows();
            List<String> candidates = new ArrayList<>();
            fixture.get("candidate_pod_uids").forEach(uid -> candidates.add(uid.asString()));
            fixture.get("events").forEach(event -> windows.record(mapper.treeToValue(event, RequestCompleted.class)));

            Instant previous = null;
            for (JsonNode tick : fixture.get("expected")) {
                var end = Instant.parse(tick.get("window_end").asString());
                if (previous != null) {
                    assertThat(end).isEqualTo(previous.plusSeconds(1));
                }
                previous = end;
                var actual = windows.summarize(end, candidates);
                assertThat(actual.insufficientData()).as("policy at %s", end)
                        .isEqualTo(tick.get("insufficient_data").asBoolean());
                assertThat(actual.eligibleForScoring()).isEqualTo(!tick.get("insufficient_data").asBoolean());
                assertThat(actual.pods()).containsOnlyKeys(candidates);
                for (JsonNode pod : tick.get("pods")) {
                    var uid = pod.get("pod_uid").asString();
                    var context = "tick=%s uid=%s expected=%s actual=%s".formatted(end, uid, pod, actual.pods().get(uid));
                    compare(pod.get("short"), actual.pods().get(uid).shortWindow(), context + " short");
                    compare(pod.get("long"), actual.pods().get(uid).longWindow(), context + " long");
                }
            }
        }
    }

    @Test
    void includesBothLeftBoundariesAndExcludesTheRightBoundary() {
        var windows = new OrderCompletionWindows();
        windows.record(event("tooOld", END.minusSeconds(30).minusNanos(1), 1000, 200, null));
        windows.record(event("longStart", END.minusSeconds(30), 30, 200, null));
        windows.record(event("beforeShort", END.minusSeconds(5).minusNanos(1), 10, 200, null));
        windows.record(event("shortStart", END.minusSeconds(5), 5, 200, null));
        windows.record(event("atEnd", END, 50, null, "timeout"));

        var current = windows.summarize(END, List.of("uid")).pods().get("uid");
        assertThat(current.shortWindow().count()).isOne();
        assertThat(current.shortWindow().meanMs()).isEqualTo(5);
        assertThat(current.longWindow().count()).isEqualTo(3);
        assertThat(current.longWindow().p95Ms()).isEqualTo(30);

        var next = windows.summarize(END.plusSeconds(1), List.of("uid")).pods().get("uid");
        assertThat(next.shortWindow().errorRate()).isEqualTo(1);
        assertThat(next.shortWindow().p95Ms()).isEqualTo(50);
        assertThat(next.longWindow().count()).isEqualTo(3);
    }

    @Test
    void deduplicatesByEventIdAndCountsAStatusAndErrorOnce() {
        var windows = new OrderCompletionWindows();
        IntStream.rangeClosed(1, 20).forEach(i -> windows.record(event(Integer.toString(i), END.minusSeconds(1), i,
                i == 1 ? 502 : 200, i == 1 ? "reset" : null)));
        windows.record(event("1", END.minusSeconds(2), 1000, 200, null));

        var snapshot = windows.summarize(END, List.of("uid"));
        assertThat(snapshot.eligibleForScoring()).isTrue();
        var stats = snapshot.pods().get("uid").shortWindow();
        assertThat(stats.count()).isEqualTo(20);
        assertThat(stats.rps()).isEqualTo(4);
        assertThat(stats.meanMs()).isEqualTo(10.5);
        assertThat(stats.p95Ms()).isEqualTo(19);
        assertThat(stats.errorRate()).isEqualTo(0.05);
    }

    @Test
    void usesLongCountForEligibilityEvenWhenTheShortWindowIsEmpty() {
        var windows = new OrderCompletionWindows();
        for (int i = 0; i < 9; i++) {
            windows.record(event(Integer.toString(i), END.minusSeconds(20), 5, 200, null));
        }
        var sparse = windows.summarize(END, List.of("uid"));
        assertThat(sparse.insufficientData()).isTrue();
        assertThat(sparse.pods().get("uid").shortWindow())
                .isEqualTo(new OrderCompletionWindows.Statistics(0, 0, null, null, null));
        windows.record(event("tenth", END.minusSeconds(15), 8, 200, null));
        assertThat(windows.summarize(END, List.of("uid")).eligibleForScoring()).isTrue();
        assertThat(windows.summarize(END, List.of("uid", "new")).eligibleForScoring()).isFalse();
    }

    static RequestCompleted event(String id, Instant at, double duration, Integer status, String error) {
        return new RequestCompleted(1, "RequestCompleted", id, "run", at, "00112233445566778899aabbccddeeff",
                "cortex-apps", "order-service", "uid", "POST /api/v1/orders", "rr", "rr",
                null, null, duration, status, error);
    }

    private void compare(JsonNode expected, OrderCompletionWindows.Statistics actual, String context) {
        assertThat(actual.count()).as(context).isEqualTo(expected.get("count").asInt());
        compareNumber(expected.get("rps"), actual.rps(), context + " rps");
        compareNumber(expected.get("mean_ms"), actual.meanMs(), context + " mean_ms");
        compareNumber(expected.get("p95_ms"), actual.p95Ms(), context + " p95_ms");
        compareNumber(expected.get("error_rate"), actual.errorRate(), context + " error_rate");
    }

    private void compareNumber(JsonNode expected, Double actual, String context) {
        if (expected.isNull()) {
            assertThat(actual).as(context).isNull();
        } else {
            assertThat(actual).as(context).isCloseTo(expected.asDouble(), within(1e-9));
        }
    }
}
