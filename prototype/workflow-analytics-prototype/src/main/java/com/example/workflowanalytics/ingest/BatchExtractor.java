package com.example.workflowanalytics.ingest;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.example.workflowanalytics.Keys;
import com.example.workflowanalytics.metadata.Catalogue;
import com.example.workflowanalytics.metadata.DefinitionRegistry;
import com.example.workflowanalytics.metadata.WorkflowDefinition;
import com.example.workflowanalytics.parquet.SchemaFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.camel.Body;
import org.apache.camel.Header;
import org.springframework.stereotype.Component;

/**
 * Turns one partition's batch of control record events into transition rows,
 * grouped into one landing file per domain and day.
 *
 * Only variables declared in the workflow definition's analytics block are copied; the payload is dropped.
 */
@Component
public class BatchExtractor {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DefinitionRegistry registry;
    private final SchemaFactory schemas;

    public BatchExtractor(DefinitionRegistry registry, SchemaFactory schemas) {
        this.registry = registry;
        this.schemas = schemas;
    }

    private record Group(String domain, String eventDate, Schema schema, List<GenericRecord> rows) {
    }

    public ExtractResult extract(@Body List<PartitionEvent> batch, @Header("partitionId") int partitionId) {
        Map<String, Group> groups = new LinkedHashMap<>();
        Map<String, Schema> schemaByDomain = new LinkedHashMap<>();
        List<Reject> rejects = new ArrayList<>();

        for (PartitionEvent event : batch) {
            try {
                JsonNode json = JSON.readTree(event.body());
                String type = required(json, "workflowType");
                Integer version = json.hasNonNull("definitionVersion") ? json.get("definitionVersion").asInt() : null;
                Optional<WorkflowDefinition> definition = registry.find(type, version);
                String domain = definition.map(d -> d.workflow().domain()).orElse(SchemaFactory.UNKNOWN_DOMAIN);
                Schema schema = schemaByDomain.computeIfAbsent(domain, schemas::forDomain);

                GenericRecord row = toRow(json, type, version, definition.orElse(null), schema);
                String eventDate = Instant.ofEpochMilli((Long) row.get("eventTimestamp"))
                        .atOffset(ZoneOffset.UTC).toLocalDate().toString();
                groups.computeIfAbsent(domain + "/" + eventDate,
                        k -> new Group(domain, eventDate, schema, new ArrayList<>())).rows().add(row);
            } catch (Exception e) {
                rejects.add(new Reject(event.sequenceNumber(), e.getClass().getSimpleName() + ": " + e.getMessage(),
                        event.body()));
            }
        }

        // The file name is derived from the batch's sequence range, so redelivering the same batch overwrites
        // the same files instead of adding new ones.
        String name = batch.isEmpty() ? "empty"
                : batch.get(0).sequenceNumber() + "-" + batch.get(batch.size() - 1).sequenceNumber();
        List<LandingFile> files = groups.values().stream()
                .map(g -> new LandingFile(String.format("landing/domain=%s/eventDate=%s/partition=%02d/part-%s.parquet",
                        g.domain(), g.eventDate(), partitionId, name), g.domain(), g.eventDate(), g.schema(), g.rows()))
                .toList();
        return new ExtractResult(files, rejects);
    }

    private GenericRecord toRow(JsonNode json, String type, Integer version, WorkflowDefinition definition,
            Schema schema) {
        List<String> flags = new ArrayList<>();
        String fromState = text(json, "fromState");
        String toState = required(json, "toState");
        String eventType = text(json, "eventType");
        Instant timestamp = Instant.parse(required(json, "timestamp"));
        String enteredAt = text(json, "enteredFromStateAt");
        JsonNode variables = json.path("variables");

        GenericRecord row = new GenericData.Record(schema);
        row.put("eventId", required(json, "id"));
        row.put("controlRecordId", required(json, "controlRecordId"));
        row.put("workflowType", type);
        row.put("definitionVersion", version);
        row.put("eventType", eventType);
        row.put("fromState", fromState);
        row.put("toState", toState);
        row.put("fromStateKey", Keys.state(type, version, fromState));
        row.put("toStateKey", Keys.state(type, version, toState));
        row.put("transitionKey", Keys.transition(type, version, fromState, eventType, toState));
        row.put("eventTimestamp", timestamp.toEpochMilli());
        if (enteredAt != null) {
            row.put("timeInFromStateMs", timestamp.toEpochMilli() - Instant.parse(enteredAt).toEpochMilli());
        }

        if (definition == null) {
            flags.add("UNKNOWN_DEFINITION");
        } else {
            Catalogue catalogue = registry.catalogue();
            String domain = definition.workflow().domain();
            for (WorkflowDefinition.Dimension d : definition.analytics().dimensions()) {
                Catalogue.Column column = catalogue.find(domain, d.column()).orElseThrow();
                JsonNode value = variables.get(d.variable());
                try {
                    Object converted = convert(value, column.type());
                    row.put(column.column(), converted);
                    if (converted == null && column.required()) {
                        flags.add("MISSING_CORE:" + column.column());
                    }
                } catch (IllegalArgumentException e) {
                    flags.add("BAD_VALUE:" + column.column());
                }
            }
            row.put("outcome", outcome(definition.analytics().outcome(), variables, toState, flags));
        }
        row.put("qualityFlag", flags.isEmpty() ? null : String.join(";", flags));
        return row;
    }

    private static String outcome(WorkflowDefinition.Outcome outcome, JsonNode variables, String toState,
            List<String> flags) {
        JsonNode node = variables.get(outcome.variable());
        String value = node == null || node.isNull() ? null : node.asText();
        if (value == null) {
            if (outcome.requiredAt().contains(toState)) {
                flags.add("MISSING_OUTCOME");
                return "UNKNOWN";
            }
            return null;
        }
        if (!outcome.values().containsKey(value)) {
            flags.add("UNLISTED_OUTCOME");
            return "UNKNOWN";
        }
        return value;
    }

    private static Object convert(JsonNode value, String type) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isValueNode()) {
            throw new IllegalArgumentException("not a scalar");
        }
        try {
            return switch (type) {
                case "long" -> value.isIntegralNumber() ? (Object) value.longValue() : Long.valueOf(value.asText());
                case "double" -> value.isNumber() ? (Object) value.doubleValue() : Double.valueOf(value.asText());
                case "boolean" -> {
                    if (value.isBoolean()) {
                        yield value.booleanValue();
                    }
                    if (value.asText().equalsIgnoreCase("true") || value.asText().equalsIgnoreCase("false")) {
                        yield Boolean.valueOf(value.asText());
                    }
                    throw new IllegalArgumentException("not a boolean");
                }
                default -> value.asText();
            };
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String text(JsonNode json, String field) {
        return json.hasNonNull(field) ? json.get(field).asText() : null;
    }

    private static String required(JsonNode json, String field) {
        String value = text(json, field);
        if (value == null) {
            throw new IllegalArgumentException("missing field '" + field + "'");
        }
        return value;
    }
}
