package com.example.workflowanalytics.reference;

import com.example.workflowanalytics.metadata.DefinitionLint;
import com.example.workflowanalytics.metadata.DefinitionRegistry;
import com.example.workflowanalytics.metadata.MetadataSource;

import org.apache.camel.builder.RouteBuilder;
import org.springframework.stereotype.Component;

/**
 * Route 3: workflow definitions to reference tables.
 *
 * In:  direct:publishReference (fired by the timer when schedules are enabled)
 * Out: reference/{workflow_type,state,transition,outcome_value,dimension}.parquet
 */
@Component
public class ReferenceRoute extends RouteBuilder {

    public static final String URI = "direct:publishReference";

    private final MetadataSource source;
    private final DefinitionLint lint;
    private final DefinitionRegistry registry;
    private final ReferenceTables tables;
    private final ReferencePublisher publisher;

    public ReferenceRoute(MetadataSource source, DefinitionLint lint, DefinitionRegistry registry,
            ReferenceTables tables, ReferencePublisher publisher) {
        this.source = source;
        this.lint = lint;
        this.registry = registry;
        this.tables = tables;
        this.publisher = publisher;
    }

    @Override
    public void configure() {
        from(URI).routeId("reference")
            .bean(source, "load").id("loadMetadata")
            .filter(method(publisher, "changed"))
                .bean(lint, "validate").id("lint")
                .bean(registry, "update")
                .bean(tables, "flatten")
                .split(body()).stopOnException()
                    .bean(publisher, "write").id("writeReference")
                .end()
                .bean(publisher, "recordHash")
            .end();

        from("timer:reference?period={{schedules.reference.period}}").routeId("reference-schedule")
            .autoStartup("{{schedules.enabled}}")
            .to(URI);
    }
}
