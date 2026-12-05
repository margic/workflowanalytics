package com.example.workflowanalytics.cosmos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.azure.cosmos.CosmosClient;
import com.azure.cosmos.CosmosClientBuilder;
import com.azure.cosmos.CosmosContainer;
import com.azure.cosmos.models.CosmosQueryRequestOptions;
import com.azure.cosmos.models.PartitionKey;
import com.azure.cosmos.models.SqlParameter;
import com.azure.cosmos.models.SqlQuerySpec;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The operational log: one Cosmos document per control record event, with its full payload,
 * partitioned by controlRecordId. Reading a workflow is a single-partition query.
 */
@Component
@ConditionalOnProperty(name = "cosmos.enabled", havingValue = "true")
public class OperationalLog {

    private static final Logger LOG = LoggerFactory.getLogger(OperationalLog.class);

    private final String endpoint;
    private final String key;
    private final String databaseName;
    private final String containerName;
    private final boolean emulator;
    private CosmosClient client;
    private volatile CosmosContainer container;

    public OperationalLog(@Value("${cosmos.endpoint}") String endpoint, @Value("${cosmos.key}") String key,
            @Value("${cosmos.database:workflow}") String databaseName,
            @Value("${cosmos.container:controlRecords}") String containerName,
            @Value("${cosmos.emulator:false}") boolean emulator) {
        this.endpoint = endpoint;
        this.key = key;
        this.databaseName = databaseName;
        this.containerName = containerName;
        this.emulator = emulator;
    }

    /** Connects on first use, waiting for the emulator to come up, and creates the database and container. */
    private CosmosContainer container() {
        CosmosContainer c = container;
        if (c == null) {
            synchronized (this) {
                c = container;
                if (c == null) {
                    container = c = connect();
                }
            }
        }
        return c;
    }

    private CosmosContainer connect() {
        if (emulator) {
            // The emulator serves a self-signed certificate that is regenerated on every start.
            System.setProperty("COSMOS.EMULATOR_SERVER_CERTIFICATE_VALIDATION_DISABLED", "true");
            System.setProperty("COSMOS.EMULATOR_HOST", java.net.URI.create(endpoint).getHost());
        }
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 40; attempt++) {
            try {
                if (client == null) {
                    client = new CosmosClientBuilder().endpoint(endpoint).key(key).gatewayMode()
                            .endpointDiscoveryEnabled(false).buildClient();
                }
                client.createDatabaseIfNotExists(databaseName);
                client.getDatabase(databaseName).createContainerIfNotExists(containerName, "/controlRecordId");
                LOG.info("Operational log ready: {} {}/{}", endpoint, databaseName, containerName);
                return client.getDatabase(databaseName).getContainer(containerName);
            } catch (RuntimeException e) {
                last = e;
                LOG.info("Waiting for Cosmos DB at {} (attempt {}): {}", endpoint, attempt, e.toString());
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last;
    }

    /** Stores one event. The document id is the event id, so a replayed event overwrites itself. */
    public void store(ObjectNode event) {
        container().upsertItem(event);
    }

    /** How many events the container holds. Reads every partition, so it is for monitoring only. */
    public long count() {
        long total = 0;
        for (Long part : container().queryItems("SELECT VALUE COUNT(1) FROM c", new CosmosQueryRequestOptions(),
                Long.class)) {
            total += part;
        }
        return total;
    }

    /** Every event of one workflow, oldest first. Reads one partition only. */
    public List<ObjectNode> eventsOf(String controlRecordId) {
        SqlQuerySpec query = new SqlQuerySpec("SELECT * FROM c WHERE c.controlRecordId = @id",
                List.of(new SqlParameter("@id", controlRecordId)));
        CosmosQueryRequestOptions options = new CosmosQueryRequestOptions()
                .setPartitionKey(new PartitionKey(controlRecordId));
        List<ObjectNode> events = new ArrayList<>();
        container().queryItems(query, options, ObjectNode.class).forEach(events::add);
        // Sorted here rather than with ORDER BY, which needs an index the emulator does not provide yet.
        events.sort(Comparator.comparing((ObjectNode e) -> e.path("timestamp").asText())
                .thenComparing(e -> e.path("id").asText()));
        return events;
    }

    @PreDestroy
    void close() {
        if (client != null) {
            client.close();
        }
    }
}
