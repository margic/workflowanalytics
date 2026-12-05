package com.example.workflowanalytics.eventhubs;

import java.time.Duration;
import java.util.List;

import com.azure.messaging.eventhubs.EventProcessorClient;
import com.azure.messaging.eventhubs.models.EventBatchContext;
import com.example.workflowanalytics.ingest.PartitionBatchPump;
import com.example.workflowanalytics.ingest.PartitionEvent;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The real partition listener for Route 1. Each batch holds one partition's events. The batch goes through
 * direct:ingestBatch synchronously and the partition's checkpoint advances only after the landing files
 * are stored, which gives at-least-once delivery; Route 2 removes the duplicates a replay creates.
 */
@Component
@ConditionalOnProperty(name = "eventhubs.ingest.enabled", havingValue = "true")
public class IngestionListener implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionListener.class);

    private final EventHubsSettings settings;
    private final PartitionBatchPump pump;
    private final String consumerGroup;
    private final int batchSize;
    private final Duration maxWait;
    private final int maxAttempts;
    private EventProcessorClient processor;

    public IngestionListener(EventHubsSettings settings, PartitionBatchPump pump,
            @Value("${eventhubs.ingest.consumer-group:analytics}") String consumerGroup,
            @Value("${eventhubs.ingest.batch-size:500}") int batchSize,
            @Value("${eventhubs.ingest.max-wait-ms:15000}") long maxWaitMs,
            @Value("${eventhubs.ingest.max-attempts:5}") int maxAttempts) {
        this.settings = settings;
        this.pump = pump;
        this.consumerGroup = consumerGroup;
        this.batchSize = batchSize;
        this.maxWait = Duration.ofMillis(maxWaitMs);
        this.maxAttempts = maxAttempts;
    }

    @Override
    public void run(ApplicationArguments args) {
        processor = settings.processor(consumerGroup)
                .processEventBatch(this::onBatch, batchSize, maxWait)
                .processError(e -> LOG.warn("Ingestion listener, partition {}: {}",
                        e.getPartitionContext().getPartitionId(), e.getThrowable().toString()))
                .buildEventProcessorClient();
        processor.start();
        LOG.info("Ingesting {} with consumer group '{}'", settings.hub(), consumerGroup);
    }

    private void onBatch(EventBatchContext context) {
        if (context.getEvents().isEmpty()) {
            return; // the wait time passed with nothing to read
        }
        int partition = Integer.parseInt(context.getPartitionContext().getPartitionId());
        List<PartitionEvent> batch = context.getEvents().stream()
                .map(e -> new PartitionEvent(e.getSequenceNumber(), e.getBodyAsString()))
                .toList();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (pump.deliver(partition, batch)) {
                context.updateCheckpoint();
                return;
            }
            pause(attempt);
        }
        // Not checkpointed: the batch is read again when the partition is next claimed or the app restarts.
        throw new IllegalStateException("Partition " + partition + " batch " + batch.get(0).sequenceNumber() + ".."
                + batch.get(batch.size() - 1).sequenceNumber() + " could not be stored");
    }

    private static void pause(int attempt) {
        try {
            Thread.sleep(1000L * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void stop() {
        if (processor != null) {
            processor.stop();
        }
    }
}
