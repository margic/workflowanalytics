package com.example.workflowanalytics.metrics;

import java.time.Instant;

import com.azure.messaging.eventhubs.EventHubClientBuilder;
import com.azure.messaging.eventhubs.EventHubProducerClient;
import com.azure.messaging.eventhubs.PartitionProperties;
import com.example.workflowanalytics.eventhubs.EventHubsSettings;

import jakarta.annotation.PreDestroy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Asks the event hub how many events each partition holds. These figures do not depend on this app's uptime. */
@Component
@ConditionalOnProperty(name = "eventhubs.ingest.enabled", havingValue = "true")
public class StreamMetrics {

    /** lastSequence is -1 for a partition that has never held an event. */
    public record Partition(int id, long lastSequence, Instant lastEnqueued) {
    }

    private final EventHubsSettings settings;
    private EventHubProducerClient client;

    public StreamMetrics(EventHubsSettings settings) {
        this.settings = settings;
    }

    public synchronized java.util.List<Partition> partitions() {
        if (client == null) {
            client = new EventHubClientBuilder().connectionString(settings.connectionString(), settings.hub())
                    .buildProducerClient();
        }
        java.util.List<Partition> out = new java.util.ArrayList<>();
        for (String id : client.getPartitionIds()) {
            PartitionProperties p = client.getPartitionProperties(id);
            out.add(new Partition(Integer.parseInt(id), p.isEmpty() ? -1 : p.getLastEnqueuedSequenceNumber(),
                    p.isEmpty() ? null : p.getLastEnqueuedTime()));
        }
        return out;
    }

    @PreDestroy
    synchronized void close() {
        if (client != null) {
            client.close();
        }
    }
}
