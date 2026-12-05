package com.example.workflowanalytics.ingest;

/** An event that could not be turned into a row, kept for inspection instead of blocking the partition. */
public record Reject(long sequenceNumber, String error, String body) {
}
