package com.example.workflowanalytics.cosmos;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The most recently updated workflows, kept in memory as events pass through.
 * Demo aid only: it lets the Angular stub report list workflows without a report and without scanning Cosmos.
 */
@Component
public class RecentWorkflows {

    public record Summary(String controlRecordId, String workflowType, int definitionVersion, String currentState,
            String lastEvent, String lastUpdated, Map<String, String> variables) {
    }

    private final int capacity;
    private final LinkedHashMap<String, Summary> byId;

    public RecentWorkflows(@Value("${demo.recent-workflows:200}") int capacity) {
        this.capacity = capacity;
        // Access order: the workflow touched last moves to the end, and the oldest falls off the front.
        this.byId = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Summary> eldest) {
                return size() > RecentWorkflows.this.capacity;
            }
        };
    }

    public synchronized void record(JsonNode event) {
        Map<String, String> variables = new LinkedHashMap<>();
        event.path("variables").fields().forEachRemaining(v -> {
            if (!v.getValue().isNull()) {
                variables.put(v.getKey(), v.getValue().asText());
            }
        });
        String id = event.path("controlRecordId").asText();
        String timestamp = event.path("timestamp").asText();
        Summary previous = byId.get(id);
        if (previous != null && previous.lastUpdated().compareTo(timestamp) > 0) {
            return; // an older event replayed out of order
        }
        byId.put(id, new Summary(id, event.path("workflowType").asText(), event.path("definitionVersion").asInt(),
                event.path("toState").asText(), event.path("eventType").asText(), timestamp, variables));
    }

    /** Newest first. */
    public synchronized List<Summary> latest(int limit) {
        List<Summary> all = new ArrayList<>(byId.values());
        Collections.reverse(all);
        return all.subList(0, Math.min(limit, all.size()));
    }
}
