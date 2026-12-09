package com.example.workflowanalytics.ingest;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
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
import com.margic.rowmap.ColumnSpec;
import com.margic.rowmap.MapResult;
import com.margic.rowmap.Policy;
import com.margic.rowmap.RowMapper;
import com.margic.rowmap.RowSpec;
import com.margic.rowmap.parquet.AvroRows;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;
import org.apache.camel.Body;
import org.apache.camel.Header;
import org.springframework.stereotype.Component;

/**
 * Turns one partition's batch of control record events into transition rows,
 * grouped into one landing file per domain and day.
 *
 * The row mapper copies values from the event unchanged, from a spec built for each workflow definition: the
 * built-in columns of {@code transition-row.yaml}, plus the catalogue columns with the sources the definition's
 * analytics block declares. Only those declared variables are copied; the payload is dropped.
 *
 * The columns the event does not hold are added here: the join keys, the time in the previous state, the
 * resolved outcome and the quality flag.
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

    /** How the events of one workflow definition become rows. The definition is null if it is unknown. */
    private record Plan(String domain, Schema schema, RowMapper mapper, WorkflowDefinition definition) {
    }

    private record Group(String domain, String eventDate, Schema schema, List<GenericRecord> rows) {
    }

    public ExtractResult extract(@Body List<PartitionEvent> batch, @Header("partitionId") int partitionId) {
        Map<String, Group> groups = new LinkedHashMap<>();
        Map<String, Plan> plans = new HashMap<>();
        List<Reject> rejects = new ArrayList<>();

        for (PartitionEvent event : batch) {
            try {
                JsonNode json = JSON.readTree(event.body());
                if (!json.hasNonNull("workflowType")) {
                    throw new IllegalArgumentException("missing field 'workflowType'");
                }
                String type = json.get("workflowType").asText();
                Integer version = json.path("definitionVersion").isInt() ? json.get("definitionVersion").intValue()
                        : null;
                Optional<WorkflowDefinition> definition = registry.find(type, version);
                Plan plan = plans.computeIfAbsent(definition.map(WorkflowDefinition::key).orElse(""),
                        k -> plan(definition.orElse(null)));

                switch (plan.mapper().map(json)) {
                    case MapResult.Rejected rejected ->
                        rejects.add(new Reject(event.sequenceNumber(), "Rejected: " + rejected.message(), event.body()));
                    case MapResult.Row row -> {
                        String eventDate = ((Instant) row.get("eventTimestamp")).atOffset(ZoneOffset.UTC)
                                .toLocalDate().toString();
                        groups.computeIfAbsent(plan.domain() + "/" + eventDate,
                                k -> new Group(plan.domain(), eventDate, plan.schema(), new ArrayList<>()))
                                .rows().add(complete(AvroRows.record(plan.schema(), row), row, json, plan.definition()));
                    }
                }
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

    /** Builds the mapper for a definition, or for events whose definition is unknown when it is null. */
    private Plan plan(WorkflowDefinition definition) {
        if (definition == null) {
            // Without a definition nothing says which variables may be extracted, so none are.
            RowSpec spec = schemas.specForDomain(SchemaFactory.UNKNOWN_DOMAIN);
            return new Plan(SchemaFactory.UNKNOWN_DOMAIN, AvroRows.schema(spec), new RowMapper(spec), null);
        }
        String domain = definition.workflow().domain();
        Catalogue catalogue = registry.catalogue();
        RowSpec spec = schemas.specForDomain(domain);
        for (WorkflowDefinition.Dimension d : definition.analytics().dimensions()) {
            Catalogue.Column column = catalogue.find(domain, d.column()).orElseThrow();
            spec = spec.with(column.column(), c -> c
                    .withFrom(ColumnSpec.pointer("variables", d.variable()))
                    .withOnInvalid(Policy.flag("BAD_VALUE:" + column.column()))
                    .withOnMissing(column.required() ? Policy.flag("MISSING_CORE:" + column.column()) : Policy.BLANK));
        }
        return new Plan(domain, AvroRows.schema(spec), new RowMapper(spec), definition);
    }

    /** Adds the columns that are not copied from the event. */
    private static GenericRecord complete(GenericRecord record, MapResult.Row row, JsonNode json,
            WorkflowDefinition definition) {
        String type = (String) row.get("workflowType");
        Integer version = (Integer) row.get("definitionVersion");
        String fromState = (String) row.get("fromState");
        String toState = (String) row.get("toState");
        record.put("fromStateKey", Keys.state(type, version, fromState));
        record.put("toStateKey", Keys.state(type, version, toState));
        record.put("transitionKey", Keys.transition(type, version, fromState, (String) row.get("eventType"), toState));
        JsonNode entered = json.path("enteredFromStateAt");
        if (!entered.isMissingNode() && !entered.isNull()) {
            record.put("timeInFromStateMs", ((Instant) row.get("eventTimestamp")).toEpochMilli()
                    - Instant.parse(entered.asText()).toEpochMilli());
        }

        List<String> flags = new ArrayList<>(row.flags());
        if (definition == null) {
            flags.add("UNKNOWN_DEFINITION");
        } else {
            record.put("outcome", outcome(definition.analytics().outcome(), json.path("variables"), toState, flags));
        }
        record.put("qualityFlag", flags.isEmpty() ? null : String.join(";", flags));
        return record;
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
}
