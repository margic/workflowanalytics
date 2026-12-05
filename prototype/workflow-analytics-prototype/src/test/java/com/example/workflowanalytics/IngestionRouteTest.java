package com.example.workflowanalytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import com.example.workflowanalytics.ingest.PartitionEvent;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;

class IngestionRouteTest extends RouteTestBase {

    @Test
    void copiesOnlyDeclaredVariablesAndDropsThePayload() {
        Map<String, Object> variables = loanVars();
        variables.put("nationalId", "undeclared-and-sensitive");

        ingest(3, List.of(new PartitionEvent(10, loan("evt-1", "CR-1", "INTAKE_COMPLETED", "INTAKE", "CREDIT_CHECK",
                "2026-12-04T09:12:06Z", variables))));

        assertThat(lake.list("landing")).containsExactly(
                "landing/domain=lending/eventDate=2026-12-04/partition=03/part-10-10.parquet");
        GenericRecord row = rows("landing").get(0);
        assertThat(str(row, "eventId")).isEqualTo("evt-1");
        assertThat(str(row, "controlRecordId")).isEqualTo("CR-1");
        assertThat(str(row, "workflowType")).isEqualTo("loan-origination");
        assertThat(row.get("definitionVersion")).isEqualTo(7);
        assertThat(str(row, "fromState")).isEqualTo("INTAKE");
        assertThat(str(row, "toState")).isEqualTo("CREDIT_CHECK");
        assertThat(str(row, "fromStateKey")).isEqualTo("loan-origination|7|INTAKE");
        assertThat(str(row, "toStateKey")).isEqualTo("loan-origination|7|CREDIT_CHECK");
        assertThat(str(row, "transitionKey")).isEqualTo("loan-origination|7|INTAKE|INTAKE_COMPLETED|CREDIT_CHECK");
        assertThat(row.get("timeInFromStateMs")).isEqualTo(3000L);
        assertThat(str(row, "customerNumber")).isEqualTo("C-0042");
        assertThat(str(row, "channel")).isEqualTo("BROKER");
        assertThat(str(row, "product")).isEqualTo("HELOC");
        assertThat(str(row, "loanPurpose")).isEqualTo("RENOVATION");
        assertThat(row.get("amount")).isEqualTo(250000L);
        assertThat(row.get("outcome")).isNull();
        assertThat(row.get("qualityFlag")).isNull();

        List<String> columns = row.getSchema().getFields().stream().map(Schema.Field::name).toList();
        assertThat(columns).doesNotContain("nationalId", "payload", "variables", "borrowerId");
        assertThat(row.toString()).doesNotContain("undeclared-and-sensitive", "secret", "base64-blob");
    }

    @Test
    void splitsOneBatchIntoAFilePerDomainAndDay() {
        ingest(5, List.of(
                new PartitionEvent(1, loan("evt-1", "CR-1", "APPLICATION_SUBMITTED", null, "INTAKE",
                        "2026-12-04T23:59:58Z", loanVars())),
                new PartitionEvent(2, account("evt-2", "CR-2", "OPENING_REQUESTED", null, "KYC",
                        "2026-12-04T23:59:59Z", accountVars())),
                new PartitionEvent(3, loan("evt-3", "CR-1", "INTAKE_COMPLETED", "INTAKE", "CREDIT_CHECK",
                        "2026-12-05T00:00:01Z", loanVars()))));

        assertThat(lake.list("landing")).containsExactly(
                "landing/domain=lending/eventDate=2026-12-04/partition=05/part-1-3.parquet",
                "landing/domain=lending/eventDate=2026-12-05/partition=05/part-1-3.parquet",
                "landing/domain=onboarding/eventDate=2026-12-04/partition=05/part-1-3.parquet");

        GenericRecord onboarding = rows("landing/domain=onboarding").get(0);
        List<String> columns = onboarding.getSchema().getFields().stream().map(Schema.Field::name).toList();
        // Core columns are shared; lending's columns are absent from the onboarding file.
        assertThat(columns).contains("customerNumber", "channel", "kycLevel", "branch")
                .doesNotContain("product", "loanPurpose", "amount");
        assertThat(str(onboarding, "customerNumber")).isEqualTo("C-0042");
        assertThat(str(onboarding, "kycLevel")).isEqualTo("ENHANCED");
        assertThat(onboarding.get("fromState")).isNull();
        assertThat(onboarding.get("timeInFromStateMs")).isNull();
    }

    @Test
    void resolvesTheOutcomeFromTheDeclaredVariable() {
        Map<String, Object> approved = loanVars();
        approved.put("decisionResult", "APPROVED");
        Map<String, Object> unlisted = loanVars();
        unlisted.put("decisionResult", "ESCALATED_TO_MARS");

        ingest(0, List.of(
                new PartitionEvent(1, loan("in-progress", "CR-1", "INTAKE_COMPLETED", "INTAKE", "CREDIT_CHECK",
                        "2026-12-04T10:00:00Z", loanVars())),
                new PartitionEvent(2, loan("approved", "CR-2", "UNDERWRITING_DECIDED", "UNDERWRITING", "CLOSED",
                        "2026-12-04T10:00:01Z", approved)),
                new PartitionEvent(3, loan("missing", "CR-3", "UNDERWRITING_DECIDED", "UNDERWRITING", "CLOSED",
                        "2026-12-04T10:00:02Z", loanVars())),
                new PartitionEvent(4, loan("unlisted", "CR-4", "UNDERWRITING_DECIDED", "UNDERWRITING", "CLOSED",
                        "2026-12-04T10:00:03Z", unlisted))));

        Map<String, GenericRecord> byId = byEventId(rows("landing"));
        assertThat(byId.get("in-progress").get("outcome")).isNull();
        assertThat(byId.get("in-progress").get("qualityFlag")).isNull();
        assertThat(str(byId.get("approved"), "outcome")).isEqualTo("APPROVED");
        assertThat(byId.get("approved").get("qualityFlag")).isNull();
        assertThat(str(byId.get("missing"), "outcome")).isEqualTo("UNKNOWN");
        assertThat(str(byId.get("missing"), "qualityFlag")).isEqualTo("MISSING_OUTCOME");
        assertThat(str(byId.get("unlisted"), "outcome")).isEqualTo("UNKNOWN");
        assertThat(str(byId.get("unlisted"), "qualityFlag")).isEqualTo("UNLISTED_OUTCOME");
    }

    @Test
    void flagsBadAndMissingAttributeValuesButKeepsTheRow() {
        Map<String, Object> variables = loanVars();
        variables.put("requestedAmount", "a lot");
        variables.remove("borrowerId");

        ingest(0, List.of(new PartitionEvent(1, loan("evt-1", "CR-1", "INTAKE_COMPLETED", "INTAKE", "CREDIT_CHECK",
                "2026-12-04T10:00:00Z", variables))));

        GenericRecord row = rows("landing").get(0);
        assertThat(row.get("amount")).isNull();
        assertThat(row.get("customerNumber")).isNull();
        assertThat(str(row, "qualityFlag")).isEqualTo("MISSING_CORE:customerNumber;BAD_VALUE:amount");
        assertThat(str(row, "product")).isEqualTo("HELOC");
    }

    @Test
    void keepsEventsWithAnUnknownDefinitionInTheirOwnFolder() {
        String event = com.example.workflowanalytics.demo.SyntheticProducer.event("evt-1", "CR-1", "loan-origination",
                99, "SOMETHING_NEW", "INTAKE", "TELEPORTED", null, java.time.Instant.parse("2026-12-04T10:00:00Z"),
                loanVars());

        ingest(7, List.of(new PartitionEvent(1, event)));

        assertThat(lake.list("landing")).containsExactly(
                "landing/domain=_unknown/eventDate=2026-12-04/partition=07/part-1-1.parquet");
        GenericRecord row = rows("landing").get(0);
        assertThat(str(row, "qualityFlag")).isEqualTo("UNKNOWN_DEFINITION");
        assertThat(str(row, "toState")).isEqualTo("TELEPORTED");
        assertThat(row.get("definitionVersion")).isEqualTo(99);
        // Without a definition nothing says which variables may be extracted, so none are.
        assertThat(row.get("customerNumber")).isNull();
    }

    @Test
    void quarantinesUnreadableEventsWithoutBlockingThePartition() {
        List<PartitionEvent> batch = List.of(
                new PartitionEvent(20, "this is not json"),
                new PartitionEvent(21, "{\"id\":\"evt-x\",\"workflowType\":\"loan-origination\"}"),
                new PartitionEvent(22, loan("evt-ok", "CR-1", "APPLICATION_SUBMITTED", null, "INTAKE",
                        "2026-12-04T10:00:00Z", loanVars())));

        boolean stored = pump.deliver(2, batch);

        assertThat(stored).isTrue();
        assertThat(pump.checkpoint(2)).isEqualTo(22);
        assertThat(rows("landing")).extracting(r -> str(r, "eventId")).containsExactly("evt-ok");
        assertThat(lake.list("quarantine")).containsExactly("quarantine/partition=02/seq-20-21.jsonl");
        String quarantined = new String(lake.read("quarantine/partition=02/seq-20-21.jsonl"), StandardCharsets.UTF_8);
        assertThat(quarantined.lines()).hasSize(2);
        assertThat(quarantined).contains("this is not json").contains("missing field");
    }

    @Test
    void redeliveringTheSameBatchOverwritesInsteadOfAdding() {
        List<PartitionEvent> batch = List.of(new PartitionEvent(1, loan("evt-1", "CR-1", "APPLICATION_SUBMITTED", null,
                "INTAKE", "2026-12-04T10:00:00Z", loanVars())));

        ingest(4, batch);
        ingest(4, batch);

        assertThat(lake.list("landing")).hasSize(1);
        assertThat(rows("landing")).hasSize(1);
    }

    private static Map<String, GenericRecord> byEventId(List<GenericRecord> rows) {
        return rows.stream().collect(java.util.stream.Collectors.toMap(r -> str(r, "eventId"), r -> r));
    }
}
