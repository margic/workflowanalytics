package com.example.workflowanalytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.example.workflowanalytics.demo.SyntheticProducer;
import com.example.workflowanalytics.ingest.PartitionEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

/** The duration limit the simulation scenario relies on. */
class SyntheticProducerTest extends RouteTestBase {

    private static final Instant START = Instant.parse("2026-09-01T00:00:00Z");

    @Test
    void withALimitWorkflowsLastFromMinutesUpToTheLimitAndNeverLonger() throws Exception {
        long limit = Duration.ofDays(14).toSeconds();
        List<Duration> durations = durations(
                new SyntheticProducer.Options(2_000, null, 0, 11L, 0.08, 0, 100, limit));

        assertThat(durations).allMatch(d -> d.toSeconds() <= limit);
        assertThat(durations).anyMatch(d -> d.compareTo(Duration.ofHours(1)) < 0);
        assertThat(durations).anyMatch(d -> d.compareTo(Duration.ofDays(3)) > 0 && d.compareTo(Duration.ofDays(7)) < 0);
        assertThat(durations).anyMatch(d -> d.compareTo(Duration.ofDays(12)) > 0);
    }

    @Test
    void withoutALimitNoWorkflowLastsLongerThanAFewDays() throws Exception {
        List<Duration> durations = durations(new SyntheticProducer.Options(2_000, null, 0, 11L, 0.08, 0, 100));

        assertThat(durations).allMatch(d -> d.compareTo(Duration.ofDays(4)) < 0);
    }

    /** First event to last event of every generated workflow. */
    private List<Duration> durations(SyntheticProducer.Options options) throws Exception {
        SyntheticProducer.Generated generated = new SyntheticProducer().generate(registry.metadata(), options, START,
                86_400, 0);
        ObjectMapper json = new ObjectMapper();
        Map<String, Instant[]> span = new HashMap<>();
        for (List<PartitionEvent> events : generated.byPartition().values()) {
            for (PartitionEvent event : events) {
                JsonNode node = json.readTree(event.body());
                Instant at = Instant.parse(node.get("timestamp").asText());
                Instant[] s = span.computeIfAbsent(node.get("controlRecordId").asText(), k -> new Instant[] { at, at });
                s[0] = at.isBefore(s[0]) ? at : s[0];
                s[1] = at.isAfter(s[1]) ? at : s[1];
            }
        }
        return span.values().stream().map(s -> Duration.between(s[0], s[1])).toList();
    }
}
