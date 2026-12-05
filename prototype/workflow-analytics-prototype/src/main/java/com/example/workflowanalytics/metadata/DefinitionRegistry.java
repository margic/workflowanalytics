package com.example.workflowanalytics.metadata;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.example.workflowanalytics.Keys;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The validated definitions currently in force, looked up by workflow type and version. */
@Component
public class DefinitionRegistry {

    private final MetadataSource source;
    private final DefinitionLint lint;
    private final long refreshMinIntervalMs;

    private volatile ValidatedMetadata current;
    private volatile Map<String, WorkflowDefinition> byKey = Map.of();
    private volatile long lastRefresh;

    public DefinitionRegistry(MetadataSource source, DefinitionLint lint,
            @Value("${metadata.refresh-min-interval-ms:5000}") long refreshMinIntervalMs) {
        this.source = source;
        this.lint = lint;
        this.refreshMinIntervalMs = refreshMinIntervalMs;
    }

    @PostConstruct
    public void refresh() {
        update(lint.validate(source.load()));
    }

    public synchronized void update(ValidatedMetadata metadata) {
        this.current = metadata;
        this.byKey = metadata.definitions().stream()
                .collect(Collectors.toUnmodifiableMap(WorkflowDefinition::key, Function.identity()));
        this.lastRefresh = System.currentTimeMillis();
    }

    /** Looks up a definition; on a miss, re-reads the metadata once (rate-limited) before giving up. */
    public Optional<WorkflowDefinition> find(String type, Integer version) {
        String key = Keys.definition(type, version);
        WorkflowDefinition def = byKey.get(key);
        if (def == null && System.currentTimeMillis() - lastRefresh >= refreshMinIntervalMs) {
            refresh();
            def = byKey.get(key);
        }
        return Optional.ofNullable(def);
    }

    public ValidatedMetadata metadata() {
        return current;
    }

    public Catalogue catalogue() {
        return current.catalogue();
    }
}
