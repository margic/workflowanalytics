package com.example.workflowanalytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.stream.Stream;

import com.example.workflowanalytics.compact.DayCompactor;
import com.example.workflowanalytics.ingest.PartitionEvent;
import com.example.workflowanalytics.parquet.SchemaFactory;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class CompactionRouteTest extends RouteTestBase {

    @Autowired
    DayCompactor compactor;
    @Autowired
    SchemaFactory schemas;

    private PartitionEvent loanEvent(long seq, String id, String controlRecordId, String timestamp) {
        return new PartitionEvent(seq, loan(id, controlRecordId, "APPLICATION_SUBMITTED", null, "INTAKE", timestamp,
                loanVars()));
    }

    @Test
    void mergesManySmallFilesIntoOneDeduplicatedFilePerDomainDayAndPartition() {
        // Three partitions, two days, two domains, and one event delivered twice.
        ingest(0, List.of(loanEvent(0, "evt-1", "CR-1", "2026-12-04T08:00:00Z"),
                loanEvent(1, "evt-2", "CR-2", "2026-12-04T09:00:00Z")));
        ingest(1, List.of(loanEvent(0, "evt-3", "CR-3", "2026-12-04T10:00:00Z")));
        ingest(1, List.of(loanEvent(0, "evt-3", "CR-3", "2026-12-04T10:00:00Z"),
                loanEvent(1, "evt-4", "CR-4", "2026-12-05T10:00:00Z")));
        ingest(2, List.of(new PartitionEvent(0, account("evt-5", "CR-5", "OPENING_REQUESTED", null, "KYC",
                "2026-12-04T11:00:00Z", accountVars()))));
        assertThat(lake.list("landing")).hasSize(5);

        compact();

        assertThat(lake.list("reporting")).containsExactly(
                "reporting/domain=lending/eventDate=2026-12-04/part-00.parquet",
                "reporting/domain=lending/eventDate=2026-12-04/part-01.parquet",
                "reporting/domain=lending/eventDate=2026-12-05/part-01.parquet",
                "reporting/domain=onboarding/eventDate=2026-12-04/part-02.parquet");
        assertThat(rows("reporting/domain=lending/eventDate=2026-12-04")).extracting(r -> str(r, "eventId"))
                .containsExactly("evt-1", "evt-2", "evt-3");
        assertThat(rows("reporting/domain=lending/eventDate=2026-12-05")).hasSize(1);
        assertThat(rows("reporting/domain=onboarding")).hasSize(1);
        assertThat(lake.list("landing")).as("landing is emptied after publishing").isEmpty();
        assertThat(hiddenFiles()).as("no temporary files are left behind").isEmpty();
    }

    @Test
    void mergesLateEventsIntoADayThatWasAlreadyCompacted() {
        ingest(0, List.of(loanEvent(0, "evt-1", "CR-1", "2026-12-04T08:00:00Z")));
        compact();
        assertThat(rows("reporting")).hasSize(1);

        // A late event for the same day and partition, plus a replay of one already published.
        ingest(0, List.of(loanEvent(40, "evt-late", "CR-9", "2026-12-04T07:00:00Z"),
                loanEvent(41, "evt-1", "CR-1", "2026-12-04T08:00:00Z")));
        compact();

        assertThat(lake.list("reporting")).hasSize(1);
        assertThat(rows("reporting")).extracting(r -> str(r, "eventId")).containsExactly("evt-1", "evt-late");
    }

    @Test
    void fillsColumnsThatOlderFilesDoNotHave() {
        // A file written before 'loanPurpose' and 'amount' were added to the catalogue.
        Schema current = schemas.forDomain("lending");
        List<Schema.Field> oldFields = current.getFields().stream()
                .filter(f -> !List.of("loanPurpose", "amount").contains(f.name()))
                .map(f -> new Schema.Field(f.name(), f.schema(), f.doc(), f.defaultVal())).toList();
        Schema old = Schema.createRecord("TransitionRow", null, "workflow.analytics", false, oldFields);
        GenericRecord oldRow = new GenericData.Record(old);
        oldRow.put("eventId", "evt-old");
        oldRow.put("controlRecordId", "CR-0");
        oldRow.put("workflowType", "loan-origination");
        oldRow.put("definitionVersion", 6);
        oldRow.put("toState", "INTAKE");
        oldRow.put("toStateKey", "loan-origination|6|INTAKE");
        oldRow.put("transitionKey", "loan-origination|6||APPLICATION_SUBMITTED|INTAKE");
        oldRow.put("eventTimestamp", java.time.Instant.parse("2026-12-04T06:00:00Z").toEpochMilli());
        oldRow.put("customerNumber", "C-0001");
        lake.writeAtomic("landing/domain=lending/eventDate=2026-12-04/partition=00/part-old.parquet",
                codec.write(old, List.of(oldRow)));
        ingest(1, List.of(loanEvent(0, "evt-new", "CR-1", "2026-12-04T08:00:00Z")));

        compact();

        List<GenericRecord> rows = rows("reporting");
        assertThat(rows).extracting(r -> str(r, "eventId")).containsExactly("evt-old", "evt-new");
        assertThat(rows.get(0).getSchema().getField("amount")).isNotNull();
        assertThat(rows.get(0).get("amount")).isNull();
        assertThat(rows.get(0).get("loanPurpose")).isNull();
        assertThat(str(rows.get(0), "customerNumber")).isEqualTo("C-0001");
        assertThat(rows.get(1).get("amount")).isEqualTo(250000L);
    }

    @Test
    void doesNothingWhileAnotherCompactionHoldsTheLock() {
        ingest(0, List.of(loanEvent(0, "evt-1", "CR-1", "2026-12-04T08:00:00Z")));

        assertThat(compactor.tryAcquire()).isTrue();
        try {
            compact();
            assertThat(lake.list("reporting")).isEmpty();
            assertThat(lake.list("landing")).hasSize(1);
        } finally {
            compactor.release();
        }

        compact();
        assertThat(lake.list("reporting")).hasSize(1);
        assertThat(compactor.tryAcquire()).as("the lock is released after a run").isTrue();
        compactor.release();
    }

    private List<String> hiddenFiles() {
        try (Stream<java.nio.file.Path> walk = Files.walk(lake.root())) {
            return walk.filter(Files::isRegularFile).map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith(".")).toList();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
