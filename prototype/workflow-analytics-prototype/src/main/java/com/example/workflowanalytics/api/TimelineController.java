package com.example.workflowanalytics.api;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.example.workflowanalytics.cosmos.OperationalLog;
import com.example.workflowanalytics.cosmos.RecentWorkflows;
import com.example.workflowanalytics.metadata.DefinitionRegistry;
import com.example.workflowanalytics.metadata.WorkflowDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The backend API behind the Angular timeline drawer. It is the only reader of Cosmos DB, and every read
 * is scoped to one controlRecordId partition. The heavy payload stays behind; the drawer gets the transitions.
 */
@RestController
@ConditionalOnProperty(name = "cosmos.enabled", havingValue = "true")
@CrossOrigin(originPatterns = "${api.allowed-origin-pattern:http://localhost:[*]}")
public class TimelineController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final OperationalLog log;
    private final DefinitionRegistry registry;
    private final RecentWorkflows recent;

    public TimelineController(OperationalLog log, DefinitionRegistry registry, RecentWorkflows recent) {
        this.log = log;
        this.registry = registry;
        this.recent = recent;
    }

    @GetMapping(value = "/api/workflows/{controlRecordId}/timeline", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> timeline(@PathVariable("controlRecordId") String controlRecordId) {
        List<ObjectNode> events = log.eventsOf(controlRecordId);
        if (events.isEmpty()) {
            return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON)
                    .body(JSON.createObjectNode().put("error", "No events for " + controlRecordId).toString());
        }
        ObjectNode last = events.get(events.size() - 1);
        String type = last.path("workflowType").asText();
        Integer version = last.hasNonNull("definitionVersion") ? last.get("definitionVersion").asInt() : null;
        Optional<WorkflowDefinition> definition = registry.find(type, version);
        String currentState = last.path("toState").asText();
        boolean terminal = definition.flatMap(d -> d.state(currentState)).map(WorkflowDefinition.State::terminal)
                .orElse(false);

        ObjectNode out = JSON.createObjectNode();
        out.put("controlRecordId", controlRecordId);
        out.put("workflowType", type);
        out.put("displayName", definition.map(d -> d.workflow().displayName()).orElse(type));
        out.set("definitionVersion", last.path("definitionVersion"));
        out.put("currentState", currentState);
        out.put("terminal", terminal);
        out.put("started", events.get(0).path("timestamp").asText());
        out.put("lastUpdated", last.path("timestamp").asText());
        definition.ifPresent(d -> {
            JsonNode outcome = last.path("variables").path(d.analytics().outcome().variable());
            if (!outcome.isMissingNode() && !outcome.isNull()) {
                out.put("outcome", outcome.asText());
                WorkflowDefinition.OutcomeValue value = d.analytics().outcome().values().get(outcome.asText());
                out.put("outcomeCategory", value == null ? "UNKNOWN" : value.category());
            }
        });
        out.set("variables", last.path("variables"));

        ArrayNode transitions = out.putArray("events");
        for (ObjectNode event : events) {
            ObjectNode t = transitions.addObject();
            t.set("id", event.path("id"));
            t.set("eventType", event.path("eventType"));
            t.set("fromState", event.path("fromState"));
            t.set("toState", event.path("toState"));
            t.set("timestamp", event.path("timestamp"));
            String from = event.path("fromState").asText(null);
            String entered = event.path("enteredFromStateAt").asText(null);
            if (from != null && entered != null) {
                long ms = Instant.parse(event.path("timestamp").asText()).toEpochMilli()
                        - Instant.parse(entered).toEpochMilli();
                t.put("timeInFromStateMs", ms);
                Long sla = definition.flatMap(d -> d.state(from)).map(WorkflowDefinition.State::slaMs).orElse(null);
                if (sla != null) {
                    t.put("slaMs", sla);
                    t.put("slaBreached", ms > sla);
                }
            }
            boolean declared = definition.map(d -> d.transitions().stream().anyMatch(x -> java.util.Objects
                    .equals(x.from(), from) && x.event().equals(event.path("eventType").asText())
                    && x.to().equals(event.path("toState").asText()))).orElse(false);
            t.put("declaredTransition", declared);
        }
        return ResponseEntity.ok(out.toString());
    }

    /** Demo aid for the Angular stub report: the workflows most recently seen on the stream. */
    @GetMapping(value = "/api/demo/recent-workflows", produces = MediaType.APPLICATION_JSON_VALUE)
    public String recentWorkflows(@RequestParam(name = "limit", defaultValue = "50") int limit) {
        return JSON.valueToTree(recent.latest(Math.min(limit, 200))).toString();
    }
}
