package com.example.workflowanalytics.ingest;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import com.example.workflowanalytics.lake.LakeStore;
import com.example.workflowanalytics.parquet.ParquetCodec;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.camel.ExchangeProperty;
import org.apache.camel.Header;
import org.springframework.stereotype.Component;

/** Writes landing files, and the quarantine file for events that could not be extracted. */
@Component
public class LandingWriter {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LakeStore lake;
    private final ParquetCodec codec;

    public LandingWriter(LakeStore lake, ParquetCodec codec) {
        this.lake = lake;
        this.codec = codec;
    }

    public void write(LandingFile file) {
        lake.writeAtomic(file.path(), codec.write(file.schema(), file.rows()));
    }

    public void quarantine(@ExchangeProperty("rejects") List<Reject> rejects, @Header("partitionId") int partitionId)
            throws JsonProcessingException {
        if (rejects == null || rejects.isEmpty()) {
            return;
        }
        StringBuilder lines = new StringBuilder();
        for (Reject r : rejects) {
            lines.append(JSON.writeValueAsString(Map.of("sequenceNumber", r.sequenceNumber(), "error", r.error(),
                    "body", r.body()))).append('\n');
        }
        String path = String.format("quarantine/partition=%02d/seq-%d-%d.jsonl", partitionId,
                rejects.get(0).sequenceNumber(), rejects.get(rejects.size() - 1).sequenceNumber());
        lake.writeAtomic(path, lines.toString().getBytes(StandardCharsets.UTF_8));
    }
}
