package com.example.workflowanalytics.eventhubs;

import java.util.HashMap;
import java.util.Map;

import com.azure.messaging.eventhubs.EventProcessorClientBuilder;
import com.azure.messaging.eventhubs.checkpointstore.blob.BlobCheckpointStore;
import com.azure.messaging.eventhubs.models.EventPosition;
import com.azure.storage.blob.BlobContainerAsyncClient;
import com.azure.storage.blob.BlobContainerClientBuilder;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Connection details for the event hub, and a builder for a partition processor on one consumer group. */
@Component
public class EventHubsSettings {

    private final String connectionString;
    private final String hub;
    private final int partitions;
    private final String checkpointConnectionString;

    public EventHubsSettings(@Value("${eventhubs.connection-string:}") String connectionString,
            @Value("${eventhubs.hub:control-record-events}") String hub,
            @Value("${eventhubs.partitions:16}") int partitions,
            @Value("${eventhubs.checkpoint.connection-string:}") String checkpointConnectionString) {
        this.connectionString = connectionString;
        this.hub = hub;
        this.partitions = partitions;
        this.checkpointConnectionString = checkpointConnectionString;
    }

    public String connectionString() {
        return connectionString;
    }

    public String hub() {
        return hub;
    }

    /**
     * A processor for one consumer group. Checkpoints go to a blob container named after the group; a partition
     * with no checkpoint starts from its earliest event, so nothing published before the first run is skipped.
     */
    public EventProcessorClientBuilder processor(String consumerGroup) {
        BlobContainerAsyncClient checkpoints = new BlobContainerClientBuilder()
                .connectionString(checkpointConnectionString)
                .containerName("checkpoints-" + consumerGroup)
                .buildAsyncClient();
        checkpoints.createIfNotExists().block();

        Map<String, EventPosition> earliest = new HashMap<>();
        for (int p = 0; p < partitions; p++) {
            earliest.put(String.valueOf(p), EventPosition.earliest());
        }
        return new EventProcessorClientBuilder()
                .connectionString(connectionString, hub)
                .consumerGroup(consumerGroup)
                .checkpointStore(new BlobCheckpointStore(checkpoints))
                .initialPartitionEventPosition(earliest);
    }
}
