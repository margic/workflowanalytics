package com.example.workflowanalytics.demo;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;

import com.example.workflowanalytics.ingest.PartitionEvent;
import com.example.workflowanalytics.metadata.Catalogue;
import com.example.workflowanalytics.metadata.ValidatedMetadata;
import com.example.workflowanalytics.metadata.WorkflowDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Generates control record events by walking the workflow definitions, the way the workflow engine would.
 * Also returns the ground truth, so tests can check what the pipeline reports against what was produced.
 */
public class SyntheticProducer {

    public static final int PARTITIONS = 16;
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param maxDurationSeconds 0 keeps every wait within a few multiples of its state's SLA, so a workflow
     *        lasts three days at most. A positive value makes about half the workflows stall in one state,
     *        so that durations vary from minutes up to this limit and no workflow runs longer than it.
     */
    public record Options(int workflows, LocalDate firstDay, int days, long seed, double stopEarlyRate,
            int invalidTransitions, int customers, long maxDurationSeconds) {

        public Options(int workflows, LocalDate firstDay, int days, long seed, double stopEarlyRate,
                int invalidTransitions, int customers) {
            this(workflows, firstDay, days, seed, stopEarlyRate, invalidTransitions, customers, 0);
        }
    }

    /** What actually happened to one generated workflow. */
    public record Truth(String controlRecordId, String workflowType, int version, String domain, Instant started,
            Map<String, Object> attributes, String outcome) {
    }

    public record Generated(Map<Integer, List<PartitionEvent>> byPartition, List<Truth> workflows, int totalEvents,
            int slaBreaches, int invalidTransitions) {
    }

    private record Pending(int partition, Instant timestamp, String body) {
    }

    public static int partitionOf(String controlRecordId) {
        return Math.floorMod(controlRecordId.hashCode(), PARTITIONS);
    }

    public Generated generate(ValidatedMetadata metadata, Options options) {
        return generate(metadata, options, options.firstDay().atStartOfDay().toInstant(ZoneOffset.UTC),
                options.days() * 86_400L, 0);
    }

    /**
     * Generates workflows that start at a random moment in the window. Ids continue after {@code idOffset},
     * so several calls can feed one stream without reusing a controlRecordId.
     */
    public Generated generate(ValidatedMetadata metadata, Options options, Instant windowStart, long windowSeconds,
            int idOffset) {
        Random random = new Random(options.seed());
        List<WorkflowDefinition> definitions = metadata.definitions();
        List<Pending> pending = new ArrayList<>();
        List<Truth> truths = new ArrayList<>();
        int breaches = 0;
        int invalidLeft = options.invalidTransitions();
        int invalidDone = 0;

        for (int w = 0; w < options.workflows(); w++) {
            WorkflowDefinition def = definitions.get(random.nextInt(definitions.size()));
            String type = def.workflow().type();
            int version = def.workflow().version();
            String controlRecordId = String.format("CR-%06d", idOffset + w + 1);
            int partition = partitionOf(controlRecordId);

            Map<String, Object> variables = new LinkedHashMap<>();
            Map<String, Object> attributes = new LinkedHashMap<>();
            for (WorkflowDefinition.Dimension d : def.analytics().dimensions()) {
                Catalogue.Column column = metadata.catalogue().find(def.workflow().domain(), d.column()).orElseThrow();
                Object value = sample(column, random, options.customers());
                variables.put(d.variable(), value);
                attributes.put(d.column(), value);
            }
            WorkflowDefinition.Outcome outcomeDef = def.analytics().outcome();
            variables.put(outcomeDef.variable(), null);
            List<String> outcomeValues = new ArrayList<>(outcomeDef.values().keySet());

            Instant time = windowStart.plusSeconds((long) (random.nextDouble() * windowSeconds));
            Instant started = time;
            Instant enteredState = null;
            String state = null;
            String outcome = null;
            boolean injectInvalid = invalidLeft > 0 && random.nextInt(Math.max(1, options.workflows() / 20)) == 0;
            int n = 0;
            // A stall: one wait, early in the workflow, that takes far longer than its SLA allows.
            long maxMs = options.maxDurationSeconds() * 1000;
            int stallStep = -1;
            long stallMs = 0;
            if (maxMs > 0 && random.nextDouble() < 0.5) {
                stallStep = 1 + random.nextInt(2);
                stallMs = (long) (maxMs * (0.05 + 0.95 * Math.pow(random.nextDouble(), 1.5)));
            }

            for (int step = 0; step < 25; step++) {
                final String current = state;
                List<WorkflowDefinition.Transition> candidates = def.transitions().stream()
                        .filter(t -> Objects.equals(t.from(), current)).toList();
                if (candidates.isEmpty() || (state != null && random.nextDouble() < options.stopEarlyRate())) {
                    break; // terminal, or still in progress
                }
                WorkflowDefinition.Transition next = candidates.get(random.nextInt(candidates.size()));
                if (state != null) {
                    Long sla = def.state(state).orElseThrow().slaMs();
                    long dwell = sla == null ? 1_000 + random.nextInt(600_000)
                            : (long) (sla * (random.nextDouble() < 0.15 ? 1.2 + random.nextDouble() * 1.8
                                    : 0.05 + random.nextDouble() * 0.85));
                    if (step == stallStep) {
                        dwell = Math.max(dwell, stallMs);
                    }
                    if (maxMs > 0) {
                        // Leave a second for each step that may still follow, so the limit holds to the end.
                        long left = maxMs - (time.toEpochMilli() - started.toEpochMilli()) - (25 - step) * 1_000L;
                        dwell = Math.max(1_000, Math.min(dwell, left));
                    }
                    if (sla != null && dwell > sla) {
                        breaches++;
                    }
                    time = time.plusMillis(dwell);
                }
                if (outcomeDef.requiredAt().contains(next.to())) {
                    outcome = outcomeValues.get(random.nextInt(outcomeValues.size()));
                    variables.put(outcomeDef.variable(), outcome);
                }
                pending.add(new Pending(partition, time, event(controlRecordId + "-" + (++n), controlRecordId, type,
                        version, next.event(), state, next.to(), enteredState, time, variables)));
                state = next.to();
                enteredState = time;

                if (injectInvalid && step == 0) {
                    // A move the definition does not allow, to exercise the invalid-transition check.
                    Instant at = time.plusMillis(1);
                    pending.add(new Pending(partition, at, event(controlRecordId + "-" + (++n), controlRecordId, type,
                            version, "MANUAL_OVERRIDE", state, state, enteredState, at, variables)));
                    invalidLeft--;
                    invalidDone++;
                    injectInvalid = false;
                }
            }
            truths.add(new Truth(controlRecordId, type, version, def.workflow().domain(), started, attributes, outcome));
        }

        pending.sort(Comparator.comparing(Pending::timestamp));
        Map<Integer, List<PartitionEvent>> byPartition = new TreeMap<>();
        for (Pending p : pending) {
            List<PartitionEvent> list = byPartition.computeIfAbsent(p.partition(), k -> new ArrayList<>());
            list.add(new PartitionEvent(list.size(), p.body()));
        }
        return new Generated(byPartition, truths, pending.size(), breaches, invalidDone);
    }

    /** Builds one control record event in the agreed JSON shape. */
    public static String event(String id, String controlRecordId, String type, Integer version, String eventType,
            String fromState, String toState, Instant enteredFromStateAt, Instant timestamp,
            Map<String, Object> variables) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", id);
        node.put("controlRecordId", controlRecordId);
        node.put("workflowType", type);
        if (version != null) {
            node.put("definitionVersion", version);
        }
        node.put("eventType", eventType);
        node.put("fromState", fromState);
        node.put("toState", toState);
        node.put("enteredFromStateAt", enteredFromStateAt == null ? null : enteredFromStateAt.toString());
        node.put("timestamp", timestamp.toString());
        node.set("variables", JSON.valueToTree(variables));
        // Stands for the heavy nested payload that must stay in Cosmos and never reach the lake.
        node.putObject("payload").put("documentImage", "base64-blob-not-for-analytics").put("internalNotes", "secret");
        return node.toString();
    }

    private static Object sample(Catalogue.Column column, Random random, int customers) {
        return switch (column.column()) {
            case "customerNumber" -> String.format("C-%04d", 1 + random.nextInt(customers));
            case "channel" -> pick(random, "BROKER", "DIRECT", "BRANCH");
            case "product" -> pick(random, "HELOC", "MORTGAGE", "PERSONAL");
            case "loanPurpose" -> pick(random, "PURCHASE", "REFINANCE", "RENOVATION");
            case "kycLevel" -> pick(random, "BASIC", "ENHANCED");
            case "branch" -> String.format("BR-%02d", 1 + random.nextInt(8));
            default -> switch (column.type()) {
                case "long" -> (Object) (long) (1_000 * (1 + random.nextInt(500)));
                case "double" -> random.nextDouble();
                case "boolean" -> random.nextBoolean();
                default -> "v" + random.nextInt(5);
            };
        };
    }

    private static String pick(Random random, String... values) {
        return values[random.nextInt(values.length)];
    }
}
