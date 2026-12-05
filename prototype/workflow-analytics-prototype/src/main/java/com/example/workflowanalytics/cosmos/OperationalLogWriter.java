package com.example.workflowanalytics.cosmos;

import java.time.Duration;

import com.azure.messaging.eventhubs.EventData;
import com.azure.messaging.eventhubs.EventProcessorClient;
import com.azure.messaging.eventhubs.models.EventBatchContext;
import com.example.workflowanalytics.eventhubs.EventHubsSettings;
import com.example.workflowanalytics.metrics.PipelineCounters;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Stand-in for the existing operational consumer: reads the same hub on its own consumer group and keeps
 * every event, payload included, in Cosmos DB. It shares nothing with the analytics pipeline but the stream.
 */
@Component
@ConditionalOnProperty(name = "cosmos.enabled", havingValue = "true")
public class OperationalLogWriter implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(OperationalLogWriter.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EventHubsSettings settings;
    private final OperationalLog log;
    private final RecentWorkflows recent;
    private final PipelineCounters counters;
    private final String consumerGroup;
    private EventProcessorClient processor;

    public OperationalLogWriter(EventHubsSettings settings, OperationalLog log, RecentWorkflows recent,
            PipelineCounters counters, @Value("${cosmos.consumer-group:operational-log}") String consumerGroup) {
        this.settings = settings;
        this.log = log;
        this.recent = recent;
        this.counters = counters;
        this.consumerGroup = consumerGroup;
    }

    @Override
    public void run(ApplicationArguments args) {
        processor = settings.processor(consumerGroup)
                .processEventBatch(this::onBatch, 100, Duration.ofSeconds(5))
                .processError(e -> LOG.warn("Operational log writer, partition {}: {}",
                        e.getPartitionContext().getPartitionId(), e.getThrowable().toString()))
                .buildEventProcessorClient();
        processor.start();
        LOG.info("Writing {} to Cosmos DB with consumer group '{}'", settings.hub(), consumerGroup);
    }

    private void onBatch(EventBatchContext context) {
        if (context.getEvents().isEmpty()) {
            return;
        }
        for (EventData data : context.getEvents()) {
            try {
                String body = data.getBodyAsString();
                JsonNode json = JSON.readTree(body);
                if (json instanceof ObjectNode event && event.hasNonNull("id") && event.hasNonNull("controlRecordId")) {
                    log.store(event);
                    recent.record(event);
                    counters.documentStored(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                } else {
                    LOG.warn("Skipped an event without id and controlRecordId at sequence {}", data.getSequenceNumber());
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                LOG.warn("Skipped unreadable event at sequence {}", data.getSequenceNumber());
            }
        }
        context.updateCheckpoint();
    }

    @PreDestroy
    void stop() {
        if (processor != null) {
            processor.stop();
        }
    }
}
