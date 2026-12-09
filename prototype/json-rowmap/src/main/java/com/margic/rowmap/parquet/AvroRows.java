package com.margic.rowmap.parquet;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import com.margic.rowmap.ColumnSpec;
import com.margic.rowmap.ColumnType;
import com.margic.rowmap.MapResult;
import com.margic.rowmap.RowSpec;

import org.apache.avro.LogicalTypes;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;

/**
 * The Avro form of a spec and its rows, which is what the Parquet writer takes.
 *
 * A required column is a plain type; any other is a union of null and the type. Timestamps are
 * {@code timestamp-millis}, dates are {@code date} and decimals are {@code decimal} on bytes.
 */
public final class AvroRows {

    private AvroRows() {
    }

    public static Schema schema(RowSpec spec) {
        List<Schema.Field> fields = new ArrayList<>();
        for (ColumnSpec c : spec.columns()) {
            Schema type = type(c.type());
            fields.add(c.required() ? new Schema.Field(c.name(), type)
                    : new Schema.Field(c.name(), Schema.createUnion(Schema.create(Schema.Type.NULL), type), null,
                            Schema.Field.NULL_DEFAULT_VALUE));
        }
        return Schema.createRecord(spec.name(), null, spec.namespace(), false, fields);
    }

    /** A record for a row. The schema must be the one {@link #schema} gives for the row's spec. */
    public static GenericRecord record(Schema schema, MapResult.Row row) {
        GenericRecord record = new GenericData.Record(schema);
        row.values().forEach((column, value) -> record.put(column, value(value)));
        return record;
    }

    private static Schema type(ColumnType type) {
        return switch (type.kind()) {
            case STRING -> Schema.create(Schema.Type.STRING);
            case INT -> Schema.create(Schema.Type.INT);
            case LONG -> Schema.create(Schema.Type.LONG);
            case DOUBLE -> Schema.create(Schema.Type.DOUBLE);
            case BOOLEAN -> Schema.create(Schema.Type.BOOLEAN);
            case TIMESTAMP -> LogicalTypes.timestampMillis().addToSchema(Schema.create(Schema.Type.LONG));
            case DATE -> LogicalTypes.date().addToSchema(Schema.create(Schema.Type.INT));
            case DECIMAL -> LogicalTypes.decimal(type.precision(), type.scale())
                    .addToSchema(Schema.create(Schema.Type.BYTES));
        };
    }

    private static Object value(Object value) {
        return switch (value) {
            case Instant instant -> instant.toEpochMilli();
            case LocalDate date -> (int) date.toEpochDay();
            case BigDecimal decimal -> ByteBuffer.wrap(decimal.unscaledValue().toByteArray());
            case null, default -> value;
        };
    }
}
