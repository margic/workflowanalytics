package com.margic.rowmap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Copies values from JSON documents into rows as a {@link RowSpec} describes. It converts each value to its
 * column's type and does nothing else: no value is computed, combined or replaced.
 *
 * Build one per spec and reuse it; it is thread-safe.
 */
public final class RowMapper {

    private record Bound(ColumnSpec spec, JsonPointer pointer) {
    }

    private final RowSpec spec;
    private final List<Bound> columns;

    /** Fails with an {@link IllegalArgumentException} if the spec has problems. */
    public RowMapper(RowSpec spec) {
        List<String> problems = spec.problems();
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("Invalid row spec " + spec.name() + ": " + problems);
        }
        this.spec = spec;
        this.columns = spec.columns().stream()
                .map(c -> new Bound(c, c.from() == null ? null : JsonPointer.compile(c.from())))
                .toList();
    }

    public RowSpec spec() {
        return spec;
    }

    public MapResult map(JsonNode document) {
        Map<String, Object> values = new LinkedHashMap<>();
        List<String> flags = new ArrayList<>();
        for (Bound column : columns) {
            ColumnSpec c = column.spec();
            Object value = null;
            if (column.pointer() != null) {
                JsonNode node = document.at(column.pointer());
                String invalid = null;
                if (!node.isMissingNode() && !node.isNull()) {
                    try {
                        value = Coercion.fromJson(node, c.type());
                    } catch (IllegalArgumentException e) {
                        invalid = e.getMessage();
                    }
                }
                if (value == null) {
                    Policy policy = invalid != null ? c.onInvalid() : c.onMissing();
                    if (policy.reject()) {
                        return new MapResult.Rejected(c.name(),
                                invalid != null ? invalid : "missing field '" + c.from() + "'");
                    }
                    if (policy.flag() != null) {
                        flags.add(policy.flag());
                    }
                }
            }
            values.put(c.name(), value);
        }
        return new MapResult.Row(spec, Collections.unmodifiableMap(values), List.copyOf(flags));
    }
}
