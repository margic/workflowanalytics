package com.example.workflowanalytics.parquet;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import com.example.workflowanalytics.metadata.Catalogue;
import com.example.workflowanalytics.metadata.DefinitionRegistry;
import com.margic.rowmap.ColumnSpec;
import com.margic.rowmap.ColumnType;
import com.margic.rowmap.RowSpec;
import com.margic.rowmap.parquet.AvroRows;

import org.apache.avro.Schema;
import org.springframework.stereotype.Component;

/**
 * Builds the transition-row spec and schema at runtime: the built-in columns of {@code transition-row.yaml},
 * then the core catalogue columns, then the columns of one domain. Core columns are therefore identical in
 * every domain's files.
 */
@Component
public class SchemaFactory {

    /** The built-in columns and their sources. */
    public static final RowSpec ENVELOPE = loadEnvelope();

    /** Names a catalogue column cannot use: the built-in columns and the two partition folders. */
    public static final Set<String> ENVELOPE_COLUMNS = envelopeColumns();

    /** Domain used for rows whose workflow definition could not be found. */
    public static final String UNKNOWN_DOMAIN = "_unknown";

    private final DefinitionRegistry registry;

    public SchemaFactory(DefinitionRegistry registry) {
        this.registry = registry;
    }

    /** The columns of a domain's files. The catalogue columns have no source until a definition maps them. */
    public RowSpec specForDomain(String domain) {
        Catalogue catalogue = registry.catalogue();
        return ENVELOPE.plus(Stream.concat(catalogue.core().stream(), catalogue.domainColumns(domain).stream())
                .map(c -> ColumnSpec.of(c.column(), ColumnType.parse(c.type())))
                .toList());
    }

    public Schema forDomain(String domain) {
        return AvroRows.schema(specForDomain(domain));
    }

    private static RowSpec loadEnvelope() {
        try (InputStream in = SchemaFactory.class.getResourceAsStream("/transition-row.yaml")) {
            RowSpec spec = RowSpec.read(in);
            List<String> problems = spec.problems();
            if (!problems.isEmpty()) {
                throw new IllegalStateException("Invalid transition-row.yaml: " + problems);
            }
            return spec;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Set<String> envelopeColumns() {
        Set<String> names = new HashSet<>(ENVELOPE.columnNames());
        names.add("domain");
        names.add("eventDate");
        return Set.copyOf(names);
    }
}
