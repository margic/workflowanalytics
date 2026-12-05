package com.example.workflowanalytics.ingest;

import java.util.List;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;

/** The rows of one batch that belong to one domain and one day, and where they will be written. */
public record LandingFile(String path, String domain, String eventDate, Schema schema, List<GenericRecord> rows) {
}
