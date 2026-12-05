package com.example.workflowanalytics.metadata;

import java.util.List;
import java.util.Map;

/** Definitions that passed the lint, plus the reasons the others were rejected. */
public record ValidatedMetadata(Catalogue catalogue, List<WorkflowDefinition> definitions,
        Map<String, List<String>> rejected, String hash) {
}
