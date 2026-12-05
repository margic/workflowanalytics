package com.example.workflowanalytics.publisher;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
            @Value("${publisher.first-id:0}") int firstId) {
        this.settings = settings;
        this.registry = registry;
        this.clock = clock;
        this.backfillWorkflows = backfillWorkflows;
        this.backfillDays = backfillDays;
        this.livePerMinute = livePerMinute;
        this.tickMs = tickMs;
        this.duplicateRate = duplicateRate;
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
