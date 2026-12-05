package com.example.workflowanalytics.parquet;

import java.util.List;
import java.util.Set;

import com.example.workflowanalytics.metadata.Catalogue;
import com.example.workflowanalytics.metadata.DefinitionRegistry;

import org.apache.avro.LogicalTypes;
import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.springframework.stereotype.Component;

/**
 * Builds the transition-row schema at runtime: built-in columns, then the core catalogue columns,
 * then the columns of one domain. Core columns are therefore identical in every domain's files.
 */
@Component
public class SchemaFactory {

    public static final Set<String> ENVELOPE_COLUMNS = Set.of("eventId", "controlRecordId", "workflowType",
            "definitionVersion", "eventType", "fromState", "toState", "fromStateKey", "toStateKey", "transitionKey",
            "eventTimestamp", "timeInFromStateMs", "outcome", "qualityFlag", "domain", "eventDate");

    /** Domain used for rows whose workflow definition could not be found. */
    public static final String UNKNOWN_DOMAIN = "_unknown";

    private final DefinitionRegistry registry;

    public SchemaFactory(DefinitionRegistry registry) {
        this.registry = registry;
    }

    public Schema forDomain(String domain) {
        Catalogue catalogue = registry.catalogue();
        Schema timestamp = LogicalTypes.timestampMillis().addToSchema(Schema.create(Schema.Type.LONG));
        SchemaBuilder.FieldAssembler<Schema> fields = SchemaBuilder.record("TransitionRow")
                .namespace("workflow.analytics").fields()
                .requiredString("eventId")
                .requiredString("controlRecordId")
                .requiredString("workflowType")
                .optionalInt("definitionVersion")
                .optionalString("eventType")
                .optionalString("fromState")
                .requiredString("toState")
                .optionalString("fromStateKey")
                .requiredString("toStateKey")
                .requiredString("transitionKey")
                .name("eventTimestamp").type(timestamp).noDefault()
                .optionalLong("timeInFromStateMs")
                .optionalString("outcome")
                .optionalString("qualityFlag");
        for (Catalogue.Column c : columns(catalogue, domain)) {
            fields = switch (c.type()) {
                case "long" -> fields.optionalLong(c.column());
                case "double" -> fields.optionalDouble(c.column());
                case "boolean" -> fields.optionalBoolean(c.column());
                default -> fields.optionalString(c.column());
            };
        }
        return fields.endRecord();
    }

    private static List<Catalogue.Column> columns(Catalogue catalogue, String domain) {
        return java.util.stream.Stream.concat(catalogue.core().stream(), catalogue.domainColumns(domain).stream())
                .toList();
    }
}
