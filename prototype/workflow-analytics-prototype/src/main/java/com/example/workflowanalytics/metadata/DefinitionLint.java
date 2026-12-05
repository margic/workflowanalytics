package com.example.workflowanalytics.metadata;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.example.workflowanalytics.parquet.SchemaFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The checks a workflow definition must pass before the pipeline will use it.
 * The same rules are meant to run when a definition is published to the metadata server.
 */
@Component
public class DefinitionLint {

    private static final Logger LOG = LoggerFactory.getLogger(DefinitionLint.class);
    private static final Set<String> TYPES = Set.of("string", "long", "double", "boolean");
    private static final Set<String> CATEGORIES = Set.of("SUCCESS", "FAILURE", "CANCELLED");

    public ValidatedMetadata validate(MetadataSnapshot snapshot) {
        List<String> catalogueProblems = checkCatalogue(snapshot.catalogue());
        if (!catalogueProblems.isEmpty()) {
            throw new IllegalStateException("Invalid column catalogue: " + catalogueProblems);
        }
        List<WorkflowDefinition> valid = new ArrayList<>();
        Map<String, List<String>> rejected = new LinkedHashMap<>();
        snapshot.unreadable().forEach((file, error) -> rejected.put(file, List.of("unreadable: " + error)));
        Set<String> seen = new HashSet<>();
        for (WorkflowDefinition def : snapshot.definitions()) {
            List<String> problems = check(snapshot.catalogue(), def);
            String name = def.workflow() == null ? "(no workflow block)" : def.key();
            if (problems.isEmpty() && !seen.add(name)) {
                problems = List.of("duplicate definition for " + name);
            }
            if (problems.isEmpty()) {
                valid.add(def);
            } else {
                rejected.put(name, problems);
                LOG.warn("Rejected workflow definition {}: {}", name, problems);
            }
        }
        return new ValidatedMetadata(snapshot.catalogue(), List.copyOf(valid), rejected, snapshot.hash());
    }

    public List<String> checkCatalogue(Catalogue catalogue) {
        List<String> problems = new ArrayList<>();
        Set<String> core = new HashSet<>();
        for (Catalogue.Column c : catalogue.core()) {
            checkColumn("core", c, core, problems);
        }
        catalogue.domains().forEach((domain, columns) -> {
            Set<String> names = new HashSet<>(core);
            for (Catalogue.Column c : columns) {
                checkColumn(domain, c, names, problems);
            }
        });
        return problems;
    }

    private void checkColumn(String tier, Catalogue.Column c, Set<String> names, List<String> problems) {
        if (c.column() == null || !TYPES.contains(c.type())) {
            problems.add(tier + ": column needs a name and a type in " + TYPES + ": " + c);
            return;
        }
        if (SchemaFactory.ENVELOPE_COLUMNS.contains(c.column())) {
            problems.add(tier + ": '" + c.column() + "' clashes with a built-in column");
        }
        if (!names.add(c.column())) {
            problems.add(tier + ": '" + c.column() + "' is defined more than once");
        }
    }

    public List<String> check(Catalogue catalogue, WorkflowDefinition def) {
        List<String> problems = new ArrayList<>();
        WorkflowDefinition.Workflow wf = def.workflow();
        if (wf == null || wf.type() == null || wf.version() == null || wf.domain() == null) {
            problems.add("workflow.type, workflow.version and workflow.domain are required");
            return problems;
        }
        if (!catalogue.domains().containsKey(wf.domain())) {
            problems.add("domain '" + wf.domain() + "' is not in the catalogue");
        }

        Set<String> states = def.states().stream().map(WorkflowDefinition.State::id).collect(Collectors.toSet());
        Set<String> terminal = def.states().stream().filter(WorkflowDefinition.State::terminal)
                .map(WorkflowDefinition.State::id).collect(Collectors.toSet());
        if (def.states().stream().noneMatch(WorkflowDefinition.State::initial)) {
            problems.add("no initial state");
        }
        if (terminal.isEmpty()) {
            problems.add("no terminal state");
        }
        for (WorkflowDefinition.Transition t : def.transitions()) {
            if (t.event() == null || t.to() == null || !states.contains(t.to())
                    || (t.from() != null && !states.contains(t.from()))) {
                problems.add("transition refers to an unknown state or has no event: " + t);
            }
        }

        WorkflowDefinition.Analytics analytics = def.analytics();
        if (analytics == null || analytics.outcome() == null || analytics.outcome().variable() == null) {
            problems.add("analytics.outcome.variable is required");
            return problems;
        }
        WorkflowDefinition.Outcome outcome = analytics.outcome();
        if (outcome.values().isEmpty()) {
            problems.add("analytics.outcome.values must list at least one value");
        }
        outcome.values().forEach((value, meta) -> {
            if (meta == null || !CATEGORIES.contains(meta.category())) {
                problems.add("outcome value '" + value + "' needs a category in " + CATEGORIES);
            }
        });
        for (String s : outcome.requiredAt()) {
            if (!states.contains(s)) {
                problems.add("outcome.requiredAt names unknown state '" + s + "'");
            }
        }
        for (String s : terminal) {
            if (!outcome.requiredAt().contains(s)) {
                problems.add("terminal state '" + s + "' is not covered by outcome.requiredAt");
            }
        }

        Set<String> mapped = new HashSet<>();
        Set<String> variables = new HashSet<>();
        for (WorkflowDefinition.Dimension d : analytics.dimensions()) {
            if (d.variable() == null || d.column() == null) {
                problems.add("dimension needs a variable and a column: " + d);
                continue;
            }
            var column = catalogue.find(wf.domain(), d.column());
            if (column.isEmpty()) {
                problems.add("column '" + d.column() + "' is not in the core or '" + wf.domain() + "' catalogue");
            } else if (d.type() != null && !d.type().equals(column.get().type())) {
                problems.add("column '" + d.column() + "' is " + column.get().type() + " in the catalogue, not " + d.type());
            }
            if (!mapped.add(d.column())) {
                problems.add("column '" + d.column() + "' is mapped more than once");
            }
            if (!variables.add(d.variable()) || d.variable().equals(outcome.variable())) {
                problems.add("variable '" + d.variable() + "' is used more than once");
            }
            if (d.availableFrom() != null && !states.contains(d.availableFrom())) {
                problems.add("dimension '" + d.column() + "' availableFrom names unknown state '" + d.availableFrom() + "'");
            }
        }
        for (Catalogue.Column c : catalogue.core()) {
            if (c.required() && !mapped.contains(c.column())) {
                problems.add("required core column '" + c.column() + "' is not mapped");
            }
        }
        return problems;
    }
}
