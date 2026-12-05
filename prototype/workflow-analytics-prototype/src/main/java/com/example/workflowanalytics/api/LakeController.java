package com.example.workflowanalytics.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import com.example.workflowanalytics.lake.LakeFile;
import com.example.workflowanalytics.lake.LakeStore;
import com.example.workflowanalytics.parquet.ParquetCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.avro.LogicalType;
import org.apache.avro.LogicalTypes;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only view of the lake for the Angular Lake page: every file with its size, and the columns and first
 * rows of one file. Like the rest of this API it has no authentication and is meant for a developer machine.
 */
@RestController
@ConditionalOnWebApplication
@CrossOrigin(originPatterns = "${api.allowed-origin-pattern:http://localhost:[*]}")
public class LakeController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PREVIEW = 200;

    private final LakeStore lake;
    private final ParquetCodec codec;
    private final String lakeType;
    private final String location;

    public LakeController(LakeStore lake, ParquetCodec codec, @Value("${lake.type:local}") String lakeType,
            @Value("${lake.root:}") String root, @Value("${adls.endpoint:}") String endpoint,
            @Value("${adls.filesystem:}") String filesystem, @Value("${adls.prefix:}") String prefix) {
        this.lake = lake;
        this.codec = codec;
        this.lakeType = lakeType;
        String folder = prefix.strip().replaceAll("^/+|/+$", "");
        this.location = "adls".equals(lakeType)
                ? endpoint.replaceAll("/+$", "") + "/" + filesystem + "/" + (folder.isEmpty() ? "" : folder + "/")
                : root;
    }

    @GetMapping(value = "/api/lake/files", produces = MediaType.APPLICATION_JSON_VALUE)
    public String files() {
        ObjectNode out = JSON.createObjectNode();
        out.put("asOf", Instant.now().toString());
        out.put("lake", lakeType);
        out.put("location", location);
        ArrayNode files = out.putArray("files");
        for (LakeFile file : lake.files("")) {
            files.addObject().put("path", file.path()).put("size", file.size())
                    .put("lastModified", file.lastModified().toString());
        }
        return out.toString();
    }

    /** The columns and first rows of a Parquet file, or the first lines of a text file. */
    @GetMapping(value = "/api/lake/file", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> file(@RequestParam("path") String path,
            @RequestParam(name = "rows", defaultValue = "50") int rows) {
        // A lake-relative path only: nothing that could step outside the lake folder.
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.contains("..")) {
            return error(400, "Not a lake path: " + path);
        }
        if (!lake.exists(path)) {
            return error(404, "No such file: " + path);
        }
        int limit = Math.max(1, Math.min(rows, MAX_PREVIEW));
        byte[] content = lake.read(path);
        ObjectNode out = JSON.createObjectNode();
        out.put("path", path);
        out.put("size", content.length);
        if (path.endsWith(".parquet")) {
            parquet(out, content, limit);
        } else if (path.endsWith(".jsonl") || path.endsWith(".json") || path.endsWith(".txt")) {
            List<String> lines = new String(content, StandardCharsets.UTF_8).lines().toList();
            out.put("format", "text");
            out.put("rows", lines.size());
            ArrayNode preview = out.putArray("lines");
            lines.stream().limit(limit).forEach(preview::add);
        } else {
            out.put("format", "other");
        }
        return ResponseEntity.ok(out.toString());
    }

    private void parquet(ObjectNode out, byte[] content, int limit) {
        List<GenericRecord> records = codec.read(content);
        out.put("format", "parquet");
        out.put("rows", records.size());
        ArrayNode columns = out.putArray("columns");
        ArrayNode preview = out.putArray("preview");
        if (records.isEmpty()) {
            return;
        }
        List<Schema.Field> fields = records.get(0).getSchema().getFields();
        for (Schema.Field field : fields) {
            Schema type = valueType(field.schema());
            LogicalType logical = type.getLogicalType();
            columns.addObject().put("name", field.name())
                    .put("type", logical == null ? type.getType().getName() : logical.getName())
                    .put("optional", field.schema().isNullable());
        }
        for (GenericRecord record : records.subList(0, Math.min(limit, records.size()))) {
            ArrayNode row = preview.addArray();
            for (Schema.Field field : fields) {
                Object value = record.get(field.pos());
                if (value == null) {
                    row.addNull();
                } else if (value instanceof Long time
                        && valueType(field.schema()).getLogicalType() instanceof LogicalTypes.TimestampMillis) {
                    row.add(Instant.ofEpochMilli(time).toString());
                } else if (value instanceof Long || value instanceof Integer) {
                    row.add(((Number) value).longValue());
                } else if (value instanceof Number number) {
                    row.add(number.doubleValue());
                } else if (value instanceof Boolean flag) {
                    row.add(flag);
                } else {
                    row.add(value.toString());
                }
            }
        }
    }

    /** The type of a column's values: an optional column is a union of null and that type. */
    private static Schema valueType(Schema schema) {
        if (schema.getType() == Schema.Type.UNION) {
            return schema.getTypes().stream().filter(t -> t.getType() != Schema.Type.NULL).findFirst().orElse(schema);
        }
        return schema;
    }

    private static ResponseEntity<String> error(int status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(JSON.createObjectNode().put("error", message).toString());
    }
}
