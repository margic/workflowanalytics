package com.example.workflowanalytics.api;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.example.workflowanalytics.cosmos.OperationalLog;
import com.example.workflowanalytics.ingest.PartitionBatchPump;
import com.example.workflowanalytics.lake.LakeFile;
import com.example.workflowanalytics.metrics.LakeMetrics;
import com.example.workflowanalytics.metrics.PipelineCounters;
import com.example.workflowanalytics.metrics.StreamMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.camel.CamelContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Size and rate figures for the Angular metrics page: how many events the hub, the lake and Cosmos DB hold,
 * how big the lake is, and how fast events arrive. Each part is measured on request and fails on its own:
 * a part that cannot be read carries an "error" and the others are still returned.
 */
@RestController
@ConditionalOnWebApplication
@CrossOrigin(originPatterns = "${api.allowed-origin-pattern:http://localhost:[*]}")
public class MetricsController {

    private static final Logger LOG = LoggerFactory.getLogger(MetricsController.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int HOURS = 24;

    private final CamelContext camel;
    private final PartitionBatchPump pump;
    private final PipelineCounters counters;
    private final LakeMetrics lakeMetrics;
    private final ObjectProvider<StreamMetrics> stream;
    private final ObjectProvider<OperationalLog> operationalLog;
    private final String lakeType;

    public MetricsController(CamelContext camel, PartitionBatchPump pump, PipelineCounters counters,
            LakeMetrics lakeMetrics, ObjectProvider<StreamMetrics> stream,
            ObjectProvider<OperationalLog> operationalLog, @Value("${lake.type:local}") String lakeType) {
        this.camel = camel;
        this.pump = pump;
        this.counters = counters;
        this.lakeMetrics = lakeMetrics;
        this.stream = stream;
        this.operationalLog = operationalLog;
        this.lakeType = lakeType;
    }

    @GetMapping(value = "/api/monitor/metrics", produces = MediaType.APPLICATION_JSON_VALUE)
    public String metrics() {
        Instant now = Instant.now();
        ObjectNode out = JSON.createObjectNode();
        out.put("asOf", now.toString());
        out.put("uptimeMs", camel.getUptime().toMillis());
        out.put("lake", lakeType);

        ObjectNode pipeline = out.putObject("pipeline");
        pipeline.put("ingestedEvents", counters.ingestedEvents());
        pipeline.put("ingestedBatches", counters.ingestedBatches());
        pipeline.put("heapUsedBytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
        pipeline.put("heapMaxBytes", Runtime.getRuntime().maxMemory());

        part(out.putObject("stream"), this::stream);
        part(out.putObject("store"), node -> lake(node, now));
        part(out.putObject("cosmos"), this::cosmos);
        return out.toString();
    }

    private interface Part {
        void fill(ObjectNode node);
    }

    private static void part(ObjectNode node, Part part) {
        try {
            part.fill(node);
        } catch (RuntimeException e) {
            LOG.warn("A metrics part could not be read: {}", e.toString());
            node.removeAll();
            node.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** What the hub holds, and how far behind it the analytics consumer is. */
    private void stream(ObjectNode node) {
        StreamMetrics metrics = stream.getIfAvailable();
        node.put("available", metrics != null);
        if (metrics == null) {
            return;
        }
        Map<Integer, Long> checkpoints = pump.checkpoints();
        long events = 0;
        long behind = 0;
        Instant lastEnqueued = null;
        List<StreamMetrics.Partition> partitions = metrics.partitions();
        for (StreamMetrics.Partition p : partitions) {
            events += p.lastSequence() + 1;
            // A partition with no checkpoint in memory has delivered nothing since this app started, so it is
            // either empty or already caught up before the restart; neither counts as behind.
            Long checkpoint = checkpoints.get(p.id());
            if (checkpoint != null) {
                behind += Math.max(0, p.lastSequence() - checkpoint);
            }
            if (p.lastEnqueued() != null && (lastEnqueued == null || p.lastEnqueued().isAfter(lastEnqueued))) {
                lastEnqueued = p.lastEnqueued();
            }
        }
        node.put("partitions", partitions.size());
        node.put("events", events);
        node.put("eventsBehind", behind);
        node.put("lastEnqueued", lastEnqueued == null ? null : lastEnqueued.toString());
    }

    private void lake(ObjectNode node, Instant now) {
        LakeMetrics.Snapshot snapshot = lakeMetrics.snapshot();

        Map<String, long[]> areas = new TreeMap<>();
        long totalBytes = 0;
        for (LakeFile file : snapshot.files()) {
            String area = file.path().contains("/") ? file.path().substring(0, file.path().indexOf('/')) : "(root)";
            long[] a = areas.computeIfAbsent(area, k -> new long[2]);
            a[0]++;
            a[1] += file.size();
            totalBytes += file.size();
        }
        node.put("files", snapshot.files().size());
        node.put("bytes", totalBytes);
        ArrayNode areaNodes = node.putArray("areas");
        areas.forEach((name, a) -> areaNodes.addObject().put("name", name).put("files", a[0]).put("bytes", a[1]));

        // Reporting day files: rows and bytes per day and per domain, and events per hour by event time.
        Map<String, long[]> days = new TreeMap<>();
        Map<String, long[]> domains = new TreeMap<>();
        Set<String> workflows = new HashSet<>();
        Instant firstHour = now.truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(HOURS - 1));
        long[] hours = new long[HOURS];
        long lastHourStart = now.minus(Duration.ofHours(1)).toEpochMilli();
        long rows = 0;
        long bytes = 0;
        long lastHourEvents = 0;
        long newest = Long.MIN_VALUE;
        for (LakeMetrics.DayFile day : snapshot.dayFiles()) {
            for (long[] t : List.of(days.computeIfAbsent(day.eventDate(), k -> new long[3]),
                    domains.computeIfAbsent(day.domain(), k -> new long[3]))) {
                t[0]++;
                t[1] += day.eventTimes().length;
                t[2] += day.bytes();
            }
            rows += day.eventTimes().length;
            bytes += day.bytes();
            workflows.addAll(day.workflows());
            for (long time : day.eventTimes()) {
                newest = Math.max(newest, time);
                if (time >= lastHourStart && time <= now.toEpochMilli()) {
                    lastHourEvents++;
                }
                long hour = Math.floorDiv(time - firstHour.toEpochMilli(), 3_600_000L);
                if (hour >= 0 && hour < HOURS) {
                    hours[(int) hour]++;
                }
            }
        }
        ObjectNode reporting = node.putObject("reporting");
        reporting.put("rows", rows);
        reporting.put("bytes", bytes);
        reporting.put("workflows", workflows.size());
        reporting.put("dayFiles", snapshot.dayFiles().size());
        reporting.put("newestEvent", newest == Long.MIN_VALUE ? null : Instant.ofEpochMilli(newest).toString());
        reporting.put("eventsLastHour", lastHourEvents);
        ArrayNode dayNodes = reporting.putArray("days");
        days.forEach((date, t) -> dayNodes.addObject().put("eventDate", date).put("files", t[0]).put("rows", t[1])
                .put("bytes", t[2]));
        ArrayNode domainNodes = reporting.putArray("domains");
        domains.forEach((domain, t) -> domainNodes.addObject().put("domain", domain).put("files", t[0])
                .put("rows", t[1]).put("bytes", t[2]));
        ArrayNode hourNodes = reporting.putArray("hours");
        for (int h = 0; h < HOURS; h++) {
            hourNodes.addObject().put("start", firstHour.plus(Duration.ofHours(h)).toString()).put("events", hours[h]);
        }
    }

    private void cosmos(ObjectNode node) {
        OperationalLog log = operationalLog.getIfAvailable();
        node.put("available", log != null);
        if (log == null) {
            return;
        }
        node.put("documents", log.count());
        // The emulator does not report storage used, so the page estimates it from the bodies seen since start.
        node.put("storedSinceStart", counters.storedDocuments());
        node.put("bodyBytesSinceStart", counters.storedDocumentBytes());
    }
}
