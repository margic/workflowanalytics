package com.example.workflowanalytics.publisher;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;

import com.azure.messaging.eventhubs.EventData;
import com.azure.messaging.eventhubs.EventDataBatch;
import com.azure.messaging.eventhubs.EventHubClientBuilder;
import com.azure.messaging.eventhubs.EventHubProducerClient;
import com.azure.messaging.eventhubs.models.CreateBatchOptions;
import com.example.workflowanalytics.demo.SyntheticProducer;
import com.example.workflowanalytics.eventhubs.EventHubsSettings;
import com.example.workflowanalytics.metadata.DefinitionRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Plays the part of the workflow engine: walks the workflow definitions and publishes one control record
 * event per state transition, with controlRecordId as the partition key.
 *
 * It first publishes a backfill of workflows that started over the past days, then keeps starting new ones.
 * Each event is published when its own timestamp arrives, so recent workflows are seen in progress and
 * move on while the demo runs.
 *
 * With publisher.simulation.days set it runs a simulation instead: that many days of workflows, ending now,
 * played back in publisher.simulation.minutes. Events keep their simulated timestamps and are published in
 * timestamp order, so the pipeline sees months of history arrive in about an hour. Then the publisher stops.
 */
@Component
@ConditionalOnProperty(name = "publisher.enabled", havingValue = "true")
public class WorkflowPublisher implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(WorkflowPublisher.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Scheduled(Instant due, long order, String controlRecordId, String body) {
    }

    private final EventHubsSettings settings;
    private final DefinitionRegistry registry;
    private final Clock clock;
    private final int backfillWorkflows;
    private final int backfillDays;
    private final double livePerMinute;
    private final long tickMs;
    private final double duplicateRate;
    private final long seed;
    private final int firstId;
    private final int simulationDays;
    private final double simulationMinutes;
    private final int simulationWorkflowsPerDay;
    private final int simulationMaxDurationDays;

    private final PriorityQueue<Scheduled> queue = new PriorityQueue<>(
            Comparator.comparing(Scheduled::due).thenComparingLong(Scheduled::order));
    private long order;
    private int nextId;
    private long sent;

    public WorkflowPublisher(EventHubsSettings settings, DefinitionRegistry registry, Clock clock,
            @Value("${publisher.backfill.workflows:600}") int backfillWorkflows,
            @Value("${publisher.backfill.days:14}") int backfillDays,
            @Value("${publisher.live.workflows-per-minute:6}") double livePerMinute,
            @Value("${publisher.tick-ms:5000}") long tickMs,
            @Value("${publisher.duplicate-rate:0.02}") double duplicateRate,
            @Value("${publisher.seed:0}") long seed,
            @Value("${publisher.first-id:0}") int firstId,
            @Value("${publisher.simulation.days:0}") int simulationDays,
            @Value("${publisher.simulation.minutes:60}") double simulationMinutes,
            @Value("${publisher.simulation.workflows-per-day:100}") int simulationWorkflowsPerDay,
            @Value("${publisher.simulation.max-duration-days:14}") int simulationMaxDurationDays) {
        this.settings = settings;
        this.registry = registry;
        this.clock = clock;
        this.backfillWorkflows = backfillWorkflows;
        this.backfillDays = backfillDays;
        this.livePerMinute = livePerMinute;
        this.tickMs = tickMs;
        this.duplicateRate = duplicateRate;
        this.simulationDays = simulationDays;
        this.simulationMinutes = simulationMinutes;
        this.simulationWorkflowsPerDay = simulationWorkflowsPerDay;
        this.simulationMaxDurationDays = simulationMaxDurationDays;
        // A fresh seed and id range per run, so two runs into the same lake never reuse a controlRecordId.
        Instant now = clock.instant();
        this.seed = seed != 0 ? seed : now.toEpochMilli();
        this.firstId = firstId != 0 ? firstId : 100_000 + (int) ((now.getEpochSecond() / 60) % 8_000) * 100;
    }

    @Override
    public void run(ApplicationArguments args) throws InterruptedException {
        nextId = firstId;
        Random random = new Random(seed);
        try (EventHubProducerClient producer = connect()) {
            if (simulationDays > 0) {
                simulate(producer, random);
                return;
            }
            Instant now = clock.instant();
            if (backfillWorkflows > 0) {
                schedule(new SyntheticProducer.Options(backfillWorkflows, null, 0, seed, 0.08,
                        Math.max(1, backfillWorkflows / 100), 150), now.minus(Duration.ofDays(backfillDays)),
                        backfillDays * 86_400L);
                LOG.info("Backfill: {} workflows over the last {} days, {} events (ids from CR-{})",
                        backfillWorkflows, backfillDays, queue.size(), firstId + 1);
            }
            double owed = 0;
            long lastReport = 0;
            while (!Thread.currentThread().isInterrupted()) {
                now = clock.instant();
                owed += livePerMinute * tickMs / 60_000.0;
                int starting = (int) owed;
                owed -= starting;
                if (starting > 0) {
                    schedule(new SyntheticProducer.Options(starting, null, 0, random.nextLong(), 0.08, 0, 150), now,
                            Math.max(1, tickMs / 1000));
                }
                publishDue(producer, now.plusMillis(tickMs), random);
                if (sent != lastReport) {
                    LOG.info("Published {} events so far; {} scheduled for later", sent, queue.size());
                    lastReport = sent;
                }
                if (livePerMinute <= 0 && queue.isEmpty()) {
                    LOG.info("Nothing left to publish");
                    return;
                }
                Thread.sleep(tickMs);
            }
        }
    }

    /**
     * Plays simulationDays of workflows, ending now, in simulationMinutes. Workflows start every day of the
     * period, fewer at weekends, and last from minutes to simulationMaxDurationDays. An event dated after
     * the end of the period is never published, which leaves the newest workflows in progress.
     */
    private void simulate(EventHubProducerClient producer, Random random) throws InterruptedException {
        Instant wallStart = clock.instant();
        Instant simStart = wallStart.minus(Duration.ofDays(simulationDays));
        double speed = simulationDays * 86_400.0 / (simulationMinutes * 60.0);

        int workflows = 0;
        for (int day = 0; day < simulationDays; day++) {
            Instant dayStart = simStart.plus(Duration.ofDays(day));
            DayOfWeek weekday = dayStart.atZone(ZoneOffset.UTC).getDayOfWeek();
            double share = weekday == DayOfWeek.SATURDAY || weekday == DayOfWeek.SUNDAY ? 0.25 : 1.0;
            int starting = (int) Math.round(simulationWorkflowsPerDay * share * (0.75 + 0.5 * random.nextDouble()));
            if (starting == 0) {
                continue;
            }
            schedule(new SyntheticProducer.Options(starting, null, 0, random.nextLong(), 0.08, day % 3 == 0 ? 1 : 0,
                    400, simulationMaxDurationDays * 86_400L), dayStart, 86_400L);
            workflows += starting;
        }
        int generated = queue.size();
        queue.removeIf(event -> event.due().isAfter(wallStart));
        LOG.info("Simulation: {} workflows starting over {} days from {}, {} events, played in {} minutes ({}x). "
                + "{} later events are left out, so the newest workflows stay in progress (ids from CR-{})",
                workflows, simulationDays, simStart, queue.size(), simulationMinutes, Math.round(speed),
                generated - queue.size(), firstId + 1);

        long tick = Math.min(tickMs, 1_000);
        long lastReport = 0;
        while (!queue.isEmpty() && !Thread.currentThread().isInterrupted()) {
            long elapsedMs = Duration.between(wallStart, clock.instant()).toMillis();
            Instant simNow = simStart.plusMillis((long) (elapsedMs * speed));
            publishDue(producer, simNow.isAfter(wallStart) ? wallStart : simNow, random);
            if (elapsedMs - lastReport >= 30_000) {
                LOG.info("Simulated to {}: published {} events; {} to go", simNow.truncatedTo(ChronoUnit.MINUTES),
                        sent, queue.size());
                lastReport = elapsedMs;
            }
            Thread.sleep(tick);
        }
        LOG.info("Simulation finished: {} events published for {} workflows", sent, workflows);
    }

    /** Generates workflows that start inside the window and queues their events by timestamp. */
    private void schedule(SyntheticProducer.Options options, Instant windowStart, long windowSeconds) {
        SyntheticProducer.Generated generated = new SyntheticProducer().generate(registry.metadata(), options,
                windowStart, windowSeconds, nextId);
        nextId += options.workflows();
        generated.byPartition().values().forEach(events -> events.forEach(e -> {
            try {
                JsonNode json = JSON.readTree(e.body());
                queue.add(new Scheduled(Instant.parse(json.get("timestamp").asText()), order++,
                        json.get("controlRecordId").asText(), e.body()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException(ex);
            }
        }));
    }

    /** Sends every event whose time has come, one batch per workflow so the partition key keeps them in order. */
    private void publishDue(EventHubProducerClient producer, Instant until, Random random) {
        Map<String, List<String>> byWorkflow = new LinkedHashMap<>();
        while (!queue.isEmpty() && !queue.peek().due().isAfter(until)) {
            Scheduled next = queue.poll();
            List<String> bodies = byWorkflow.computeIfAbsent(next.controlRecordId(), k -> new ArrayList<>());
            bodies.add(next.body());
            if (random.nextDouble() < duplicateRate) {
                bodies.add(next.body()); // a producer retry: the same event twice
            }
        }
        byWorkflow.forEach((controlRecordId, bodies) -> {
            CreateBatchOptions options = new CreateBatchOptions().setPartitionKey(controlRecordId);
            EventDataBatch batch = producer.createBatch(options);
            for (String body : bodies) {
                if (!batch.tryAdd(new EventData(body))) {
                    producer.send(batch);
                    batch = producer.createBatch(options);
                    batch.tryAdd(new EventData(body));
                }
            }
            producer.send(batch);
            sent += bodies.size();
        });
    }

    /** The emulator takes a while to start; keep trying until the hub answers. */
    private EventHubProducerClient connect() throws InterruptedException {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 40; attempt++) {
            EventHubProducerClient producer = new EventHubClientBuilder()
                    .connectionString(settings.connectionString(), settings.hub()).buildProducerClient();
            try {
                long partitions = producer.getPartitionIds().stream().count();
                LOG.info("Connected to {} ({} partitions)", settings.hub(), partitions);
                return producer;
            } catch (RuntimeException e) {
                last = e;
                producer.close();
                LOG.info("Waiting for Event Hubs (attempt {}): {}", attempt, e.toString());
                Thread.sleep(5000);
            }
        }
        throw last;
    }
}
