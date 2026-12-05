package com.example.workflowanalytics.metadata;

import java.util.List;
import java.util.Map;

/** Everything read from the metadata source in one pass, before validation. */
public record MetadataSnapshot(Catalogue catalogue, List<WorkflowDefinition> definitions,
        Map<String, String> unreadable, String hash) {
}
