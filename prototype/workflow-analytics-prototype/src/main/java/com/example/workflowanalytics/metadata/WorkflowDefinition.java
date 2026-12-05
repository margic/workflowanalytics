package com.example.workflowanalytics.metadata;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.example.workflowanalytics.Keys;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** A state-machine workflow definition, including the analytics block that says what to extract. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WorkflowDefinition(Workflow workflow, List<State> states, List<Transition> transitions,
        Analytics analytics) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Workflow(String type, Integer version, String domain, String displayName, String bpmnProcessId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record State(String id, boolean initial, boolean terminal, Long slaMs) {
    }

    /** A null {@code from} is the transition that starts the workflow. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Transition(String from, String event, String to) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Analytics(Outcome outcome, List<Dimension> dimensions) {
        public Analytics {
            dimensions = dimensions == null ? List.of() : dimensions;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Outcome(String variable, List<String> requiredAt, Map<String, OutcomeValue> values) {
        public Outcome {
            requiredAt = requiredAt == null ? List.of() : requiredAt;
            values = values == null ? Map.of() : values;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OutcomeValue(String category) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Dimension(String variable, String column, String type, String availableFrom, boolean mutable) {
    }

    public WorkflowDefinition {
        states = states == null ? List.of() : states;
        transitions = transitions == null ? List.of() : transitions;
    }

    public String key() {
        return Keys.definition(workflow.type(), workflow.version());
    }

    public Optional<State> state(String id) {
        return states.stream().filter(s -> s.id().equals(id)).findFirst();
    }
}
