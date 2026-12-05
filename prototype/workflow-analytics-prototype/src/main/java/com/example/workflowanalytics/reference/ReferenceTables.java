package com.example.workflowanalytics.reference;

import java.util.ArrayList;
import java.util.List;

import com.example.workflowanalytics.Keys;
import com.example.workflowanalytics.metadata.ValidatedMetadata;
import com.example.workflowanalytics.metadata.WorkflowDefinition;

import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.springframework.stereotype.Component;

/** Flattens every valid definition, in every version, into the dimension tables the report model joins to. */
@Component
public class ReferenceTables {

    private static final Schema WORKFLOW_TYPE = SchemaBuilder.record("WorkflowType").fields()
            .requiredString("definitionKey").requiredString("workflowType").requiredInt("definitionVersion")
            .requiredString("domain").optionalString("displayName").optionalString("bpmnProcessId")
            .requiredString("outcomeVariable").endRecord();

    private static final Schema STATE = SchemaBuilder.record("State").fields()
            .requiredString("stateKey").requiredString("workflowType").requiredInt("definitionVersion")
            .requiredString("state").requiredBoolean("initial").requiredBoolean("terminal")
            .optionalLong("slaMs").endRecord();

    private static final Schema TRANSITION = SchemaBuilder.record("TransitionDefinition").fields()
            .requiredString("transitionKey").requiredString("workflowType").requiredInt("definitionVersion")
            .optionalString("fromState").requiredString("eventType").requiredString("toState").endRecord();

    private static final Schema OUTCOME_VALUE = SchemaBuilder.record("OutcomeValue").fields()
            .requiredString("outcomeKey").requiredString("workflowType").requiredInt("definitionVersion")
            .requiredString("outcome").requiredString("category").endRecord();

    private static final Schema DIMENSION = SchemaBuilder.record("Dimension").fields()
            .requiredString("workflowType").requiredInt("definitionVersion").requiredString("domain")
            .requiredString("variable").requiredString("column").requiredString("tier")
            .requiredString("type").endRecord();

    public List<ReferenceTable> flatten(ValidatedMetadata metadata) {
        List<GenericRecord> types = new ArrayList<>();
        List<GenericRecord> states = new ArrayList<>();
        List<GenericRecord> transitions = new ArrayList<>();
        List<GenericRecord> outcomes = new ArrayList<>();
        List<GenericRecord> dimensions = new ArrayList<>();

        for (WorkflowDefinition def : metadata.definitions()) {
            String type = def.workflow().type();
            Integer version = def.workflow().version();
            String domain = def.workflow().domain();

            GenericRecord t = new GenericData.Record(WORKFLOW_TYPE);
            t.put("definitionKey", def.key());
            t.put("workflowType", type);
            t.put("definitionVersion", version);
            t.put("domain", domain);
            t.put("displayName", def.workflow().displayName());
            t.put("bpmnProcessId", def.workflow().bpmnProcessId());
            t.put("outcomeVariable", def.analytics().outcome().variable());
            types.add(t);

            for (WorkflowDefinition.State s : def.states()) {
                GenericRecord r = base(STATE, type, version);
                r.put("stateKey", Keys.state(type, version, s.id()));
                r.put("state", s.id());
                r.put("initial", s.initial());
                r.put("terminal", s.terminal());
                r.put("slaMs", s.slaMs());
                states.add(r);
            }
            for (WorkflowDefinition.Transition tr : def.transitions()) {
                GenericRecord r = base(TRANSITION, type, version);
                r.put("transitionKey", Keys.transition(type, version, tr.from(), tr.event(), tr.to()));
                r.put("fromState", tr.from());
                r.put("eventType", tr.event());
                r.put("toState", tr.to());
                transitions.add(r);
            }
            def.analytics().outcome().values().forEach((value, meta) -> {
                GenericRecord r = base(OUTCOME_VALUE, type, version);
                r.put("outcomeKey", Keys.outcome(type, version, value));
                r.put("outcome", value);
                r.put("category", meta.category());
                outcomes.add(r);
            });
            for (WorkflowDefinition.Dimension d : def.analytics().dimensions()) {
                GenericRecord r = base(DIMENSION, type, version);
                r.put("domain", domain);
                r.put("variable", d.variable());
                r.put("column", d.column());
                r.put("tier", metadata.catalogue().isCore(d.column()) ? "core" : "domain");
                r.put("type", metadata.catalogue().find(domain, d.column()).orElseThrow().type());
                dimensions.add(r);
            }
        }
        return List.of(new ReferenceTable("workflow_type", WORKFLOW_TYPE, types),
                new ReferenceTable("state", STATE, states),
                new ReferenceTable("transition", TRANSITION, transitions),
                new ReferenceTable("outcome_value", OUTCOME_VALUE, outcomes),
                new ReferenceTable("dimension", DIMENSION, dimensions));
    }

    private static GenericRecord base(Schema schema, String type, Integer version) {
        GenericRecord r = new GenericData.Record(schema);
        r.put("workflowType", type);
        r.put("definitionVersion", version);
        return r;
    }
}
