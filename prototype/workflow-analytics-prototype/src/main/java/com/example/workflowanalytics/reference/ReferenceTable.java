package com.example.workflowanalytics.reference;

import java.util.List;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;

public record ReferenceTable(String name, Schema schema, List<GenericRecord> rows) {

    public String path() {
        return "reference/" + name + ".parquet";
    }
}
