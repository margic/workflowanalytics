package com.margic.rowmap;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

/**
 * The metadata that says how a JSON document becomes one row: the columns in order, their types and where in
 * the document each value is copied from.
 *
 * @param name      the row's name; it becomes the record name in the Parquet file's schema
 * @param namespace optional namespace for that record name
 * @param columns   the columns, in file order
 */
public record RowSpec(String name, String namespace, List<ColumnSpec> columns) {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    public RowSpec {
        columns = columns == null ? List.of() : List.copyOf(columns);
    }

    /** Reads a spec written in YAML or JSON. An unknown key is an error. */
    public static RowSpec read(InputStream in) {
        try {
            return YAML.readValue(in, RowSpec.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static RowSpec read(String text) {
        try {
            return YAML.readValue(text, RowSpec.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Optional<ColumnSpec> column(String column) {
        return columns.stream().filter(c -> c.name().equals(column)).findFirst();
    }

    public List<String> columnNames() {
        return columns.stream().map(ColumnSpec::name).toList();
    }

    /** This spec with more columns at the end, so that specs can be built in layers. */
    public RowSpec plus(List<ColumnSpec> more) {
        List<ColumnSpec> all = new ArrayList<>(columns);
        all.addAll(more);
        return new RowSpec(name, namespace, all);
    }

    /** This spec with one column changed, for example to give it a source. */
    public RowSpec with(String column, UnaryOperator<ColumnSpec> change) {
        if (column(column).isEmpty()) {
            throw new IllegalArgumentException("no column '" + column + "' in " + name);
        }
        return new RowSpec(name, namespace,
                columns.stream().map(c -> c.name().equals(column) ? change.apply(c) : c).toList());
    }

    /** What is wrong with this spec; empty if it can be used. */
    public List<String> problems() {
        List<String> problems = new ArrayList<>();
        if (name == null || !NAME.matcher(name).matches()) {
            problems.add("the spec needs a name made of letters, digits and underscores");
        }
        if (columns.isEmpty()) {
            problems.add("the spec has no columns");
        }
        Set<String> names = new HashSet<>();
        for (ColumnSpec c : columns) {
            if (c.name() == null || !NAME.matcher(c.name()).matches() || c.type() == null) {
                problems.add("a column needs a type and a name made of letters, digits and underscores: " + c);
                continue;
            }
            String at = "column '" + c.name() + "'";
            if (!names.add(c.name())) {
                problems.add(at + " is defined more than once");
            }
            if (c.from() != null && !isPointer(c.from())) {
                problems.add(at + ": 'from' is not a JSON Pointer, which starts with '/': " + c.from());
            }
            if (c.required() && c.from() != null && !(c.onMissing().reject() && c.onInvalid().reject())) {
                problems.add(at + " is required, so onMissing and onInvalid must be reject");
            }
        }
        return problems;
    }

    private static boolean isPointer(String text) {
        try {
            JsonPointer.compile(text);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
