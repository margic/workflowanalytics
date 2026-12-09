package com.margic.rowmap.parquet;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.margic.rowmap.MapResult;
import com.margic.rowmap.RowMapper;
import com.margic.rowmap.RowSpec;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Writes mapped rows to Parquet and reads the file with DuckDB, as a reporting tool would. */
class ParquetRoundTripTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final RowSpec SPEC = RowSpec.read("""
            name: PaymentRow
            namespace: test.payments
            columns:
              - { name: id,     type: string,          from: /id, required: true }
              - { name: count,  type: int,             from: /count }
              - { name: units,  type: long,            from: /units }
              - { name: rate,   type: double,          from: /rate }
              - { name: settled, type: boolean,        from: /settled }
              - { name: paidAt, type: timestamp,       from: /paidAt }
              - { name: dueOn,  type: date,            from: /dueOn }
              - { name: amount, type: "decimal(12,2)", from: /amount }
            """);

    @TempDir
    Path folder;

    @Test
    void otherToolsSeeTheDeclaredTypesAndValues() throws Exception {
        RowMapper mapper = new RowMapper(SPEC);
        Schema schema = AvroRows.schema(SPEC);
        List<GenericRecord> records = new ArrayList<>();
        for (String json : List.of(
                "{\"id\":\"p-1\",\"count\":2,\"units\":5000000000,\"rate\":0.25,\"settled\":true,"
                        + "\"paidAt\":\"2026-12-04T09:12:06Z\",\"dueOn\":\"2026-12-31\",\"amount\":\"-1234.50\"}",
                "{\"id\":\"p-2\"}")) {
            records.add(AvroRows.record(schema, (MapResult.Row) mapper.map(JSON.readTree(json))));
        }

        byte[] file = ParquetBytes.write(schema, records, "ZSTD");

        assertThat(ParquetBytes.read(file)).hasSize(2);
        Path path = folder.resolve("payments.parquet");
        Files.write(path, file);
        String source = "read_parquet('" + path.toString().replace('\\', '/') + "')";
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:"); Statement sql = db.createStatement()) {
            List<String> types = new ArrayList<>();
            try (ResultSet rs = sql.executeQuery("DESCRIBE SELECT * FROM " + source)) {
                while (rs.next()) {
                    types.add(rs.getString("column_name") + " " + rs.getString("column_type"));
                }
            }
            assertThat(types).containsExactly("id VARCHAR", "count INTEGER", "units BIGINT", "rate DOUBLE",
                    "settled BOOLEAN", "paidAt TIMESTAMP WITH TIME ZONE", "dueOn DATE", "amount DECIMAL(12,2)");

            try (ResultSet rs = sql.executeQuery("SELECT count, units, rate, settled, epoch_ms(paidAt) AS paidMs, "
                    + "CAST(dueOn AS VARCHAR) AS due, amount FROM " + source + " WHERE id = 'p-1'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("count")).isEqualTo(2);
                assertThat(rs.getLong("units")).isEqualTo(5_000_000_000L);
                assertThat(rs.getDouble("rate")).isEqualTo(0.25);
                assertThat(rs.getBoolean("settled")).isTrue();
                assertThat(rs.getLong("paidMs")).isEqualTo(java.time.Instant.parse("2026-12-04T09:12:06Z").toEpochMilli());
                assertThat(rs.getString("due")).isEqualTo("2026-12-31");
                assertThat(rs.getBigDecimal("amount")).isEqualTo(new BigDecimal("-1234.50"));
            }
            try (ResultSet rs = sql.executeQuery(
                    "SELECT count(*) FROM " + source + " WHERE id = 'p-2' AND amount IS NULL AND paidAt IS NULL")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
    }
}
