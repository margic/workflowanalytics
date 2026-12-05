package com.example.workflowanalytics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.workflowanalytics.compact.CompactionRoute;
import com.example.workflowanalytics.demo.SyntheticProducer;
import com.example.workflowanalytics.ingest.IngestionRoute;
import com.example.workflowanalytics.ingest.PartitionBatchPump;
import com.example.workflowanalytics.ingest.PartitionEvent;
import com.example.workflowanalytics.lake.LocalLakeStore;
import com.example.workflowanalytics.metadata.DefinitionRegistry;
import com.example.workflowanalytics.parquet.ParquetCodec;
import com.example.workflowanalytics.reference.ReferenceRoute;

import org.apache.avro.generic.GenericRecord;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.test.spring.junit5.CamelSpringBootTest;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Boots the real Camel routes against a temporary local lake and the sample metadata folder. */
@CamelSpringBootTest
@SpringBootTest(properties = { "demo.enabled=false", "schedules.enabled=false", "metadata.refresh-min-interval-ms=0" })
abstract class RouteTestBase {

    static final Path LAKE = tempDir();

    @DynamicPropertySource
    static void lakeRoot(DynamicPropertyRegistry registry) {
        registry.add("lake.root", LAKE::toString);
    }

    @Autowired
    protected CamelContext camel;
    @Autowired
    protected ProducerTemplate template;
    @Autowired
    protected LocalLakeStore lake;
    @Autowired
    protected ParquetCodec codec;
    @Autowired
    protected DefinitionRegistry registry;
    @Autowired
    protected PartitionBatchPump pump;

    @BeforeEach
    void cleanLake() {
        lake.deleteAll();
        pump.reset();
    }

    protected void ingest(int partition, List<PartitionEvent> batch) {
        template.requestBodyAndHeader(IngestionRoute.URI, batch, "partitionId", partition);
    }

    protected void compact() {
        template.sendBody(CompactionRoute.URI, null);
    }

    protected void publishReference() {
        template.sendBody(ReferenceRoute.URI, null);
    }

    /** All rows of every Parquet file under the prefix. */
    protected List<GenericRecord> rows(String prefix) {
        List<GenericRecord> rows = new ArrayList<>();
        for (String path : lake.list(prefix)) {
            if (path.endsWith(".parquet")) {
                rows.addAll(codec.read(lake.read(path)));
            }
        }
        return rows;
    }

    protected static String str(GenericRecord row, String field) {
        Object value = row.get(field);
        return value == null ? null : value.toString();
    }

    protected static Map<String, Object> vars(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    /** A loan-origination v7 event with sensible defaults. */
    protected static String loan(String id, String controlRecordId, String eventType, String from, String to,
            String timestamp, Map<String, Object> variables) {
        Instant ts = Instant.parse(timestamp);
        return SyntheticProducer.event(id, controlRecordId, "loan-origination", 7, eventType, from, to,
                from == null ? null : ts.minusSeconds(3), ts, variables);
    }

    protected static String account(String id, String controlRecordId, String eventType, String from, String to,
            String timestamp, Map<String, Object> variables) {
        Instant ts = Instant.parse(timestamp);
        return SyntheticProducer.event(id, controlRecordId, "account-opening", 3, eventType, from, to,
                from == null ? null : ts.minusSeconds(60), ts, variables);
    }

    protected static Map<String, Object> loanVars() {
        return vars("borrowerId", "C-0042", "salesChannel", "BROKER", "productCode", "HELOC", "purpose", "RENOVATION",
                "requestedAmount", 250000, "decisionResult", null);
    }

    protected static Map<String, Object> accountVars() {
        return vars("custNo", "C-0042", "channel", "DIRECT", "kyc", "ENHANCED", "branchCode", "BR-03", "result", null);
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("workflow-lake-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
