package com.example.workflowanalytics.metadata;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The shared column catalogue. Core columns exist in every domain's files;
 * domain columns exist only in that domain's files.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Catalogue(List<Column> core, Map<String, List<Column>> domains) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Column(String column, String type, boolean required) {
    }

    public Catalogue {
        core = core == null ? List.of() : core;
        domains = domains == null ? Map.of() : domains;
    }

    public List<Column> domainColumns(String domain) {
        return domains.getOrDefault(domain, List.of());
    }

    /** Finds a column in the core tier or in the given domain's tier. */
    public Optional<Column> find(String domain, String column) {
        return java.util.stream.Stream.concat(core.stream(), domainColumns(domain).stream())
                .filter(c -> c.column().equals(column))
                .findFirst();
    }

    public boolean isCore(String column) {
        return core.stream().anyMatch(c -> c.column().equals(column));
    }
}
