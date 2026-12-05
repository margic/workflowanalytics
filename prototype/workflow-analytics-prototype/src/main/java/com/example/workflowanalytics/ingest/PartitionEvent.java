package com.example.workflowanalytics.ingest;

/** One event as delivered by an Event Hubs partition: its sequence number and its JSON body. */
public record PartitionEvent(long sequenceNumber, String body) {
}
