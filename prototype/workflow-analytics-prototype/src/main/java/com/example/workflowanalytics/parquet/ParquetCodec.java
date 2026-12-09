package com.example.workflowanalytics.parquet;

import java.util.List;

import com.margic.rowmap.parquet.ParquetBytes;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Encodes Avro generic records to a Parquet file held in memory, and back, with the configured compression. */
@Component
public class ParquetCodec {

    private final String compression;

    public ParquetCodec(@Value("${parquet.compression:ZSTD}") String compression) {
        this.compression = compression;
    }

    public byte[] write(Schema schema, List<GenericRecord> rows) {
        return ParquetBytes.write(schema, rows, compression);
    }

    public List<GenericRecord> read(byte[] file) {
        return ParquetBytes.read(file);
    }
}
