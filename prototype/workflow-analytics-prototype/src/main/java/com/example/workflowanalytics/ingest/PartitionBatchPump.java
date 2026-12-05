package com.example.workflowanalytics.ingest;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.example.workflowanalytics.metrics.PipelineCounters;

import org.apache.camel.ProducerTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Stand-in for the Event Hubs partition listener. It hands a batch to the ingestion route and advances
 * that partition's checkpoint only when the route succeeded. A real listener would do the same with the
 * Azure SDK's batch callback and its checkpoint store.
 */
@Component
public class PartitionBatchPump {

    private static final Logger LOG = LoggerFactory.getLogger(PartitionBatchPump.class);

    private final ProducerTemplate template;
    private final PipelineCounters counters;
    private final Map<Integer, Long> checkpoints = new ConcurrentHashMap<>();

    public PartitionBatchPump(ProducerTemplate template, PipelineCounters counters) {
        this.template = template;
        this.counters = counters;
    }

    /** Delivers one batch. Returns true and checkpoints when it was stored; false leaves the checkpoint alone. */
    public boolean deliver(int partitionId, List<PartitionEvent> batch) {
        if (batch.isEmpty()) {
            return true;
        }
        try {
            template.requestBodyAndHeader(IngestionRoute.URI, batch, "partitionId", partitionId);
            checkpoints.put(partitionId, batch.get(batch.size() - 1).sequenceNumber());
            counters.batchIngested(batch.size());
            return true;
        } catch (RuntimeException e) {
            LOG.warn("Partition {} batch {}..{} failed and will be redelivered: {}", partitionId,
                    batch.get(0).sequenceNumber(), batch.get(batch.size() - 1).sequenceNumber(), e.getMessage());
            return false;
        }
    }

    /** Delivers everything after the partition's checkpoint in batches, retrying a failed batch. */
    public void drain(int partitionId, List<PartitionEvent> events, int batchSize, int maxAttempts) {
        int attempts = 0;
        while (true) {
            long checkpoint = checkpoint(partitionId);
            List<PartitionEvent> batch = events.stream()
                    .filter(e -> e.sequenceNumber() > checkpoint).limit(batchSize).toList();
            if (batch.isEmpty()) {
                return;
            }
            if (deliver(partitionId, batch)) {
                attempts = 0;
            } else if (++attempts >= maxAttempts) {
                throw new IllegalStateException("Partition " + partitionId + " is stuck after " + attempts + " attempts");
            }
        }
    }

    /** Sequence number of the last event known to be stored, or -1 when nothing has been checkpointed. */
    public long checkpoint(int partitionId) {
        return checkpoints.getOrDefault(partitionId, -1L);
    }

    /** Every partition's checkpoint, for monitoring. */
    public Map<Integer, Long> checkpoints() {
        return Map.copyOf(checkpoints);
    }

    public void reset() {
        checkpoints.clear();
    }
}
