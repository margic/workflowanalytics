package com.example.workflowanalytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import com.example.workflowanalytics.metadata.MetadataSource;

import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReferenceRouteTest extends RouteTestBase {

    @Autowired
    MetadataSource source;

    @Test
    void publishesOneTablePerConceptCoveringEveryDefinitionVersion() {
        publishReference();

        assertThat(lake.list("reference")).containsExactly("reference/_metadata.sha256", "reference/dimension.parquet",
                "reference/outcome_value.parquet", "reference/state.parquet", "reference/transition.parquet",
                "reference/workflow_type.parquet");

        assertThat(rows("reference/workflow_type.parquet")).extracting(r -> str(r, "definitionKey"))
                .containsExactlyInAnyOrder("loan-origination|6", "loan-origination|7", "account-opening|3");

        List<GenericRecord> states = rows("reference/state.parquet");
        // Version 7 added MANUAL_REVIEW; version 6 history must not gain it.
        assertThat(states).extracting(r -> str(r, "stateKey"))
                .contains("loan-origination|7|MANUAL_REVIEW", "loan-origination|6|CREDIT_CHECK")
                .doesNotContain("loan-origination|6|MANUAL_REVIEW");
        GenericRecord closed = states.stream().filter(r -> str(r, "stateKey").equals("loan-origination|7|CLOSED"))
                .findFirst().orElseThrow();
        assertThat(closed.get("terminal")).isEqualTo(true);
        GenericRecord underwriting = states.stream()
                .filter(r -> str(r, "stateKey").equals("loan-origination|7|UNDERWRITING")).findFirst().orElseThrow();
        assertThat(underwriting.get("slaMs")).isEqualTo(86_400_000L);

        assertThat(rows("reference/transition.parquet")).extracting(r -> str(r, "transitionKey"))
                .contains("loan-origination|7||APPLICATION_SUBMITTED|INTAKE",
                        "loan-origination|7|CREDIT_CHECK|CREDIT_CHECK_FAILED|MANUAL_REVIEW",
                        "loan-origination|6|CREDIT_CHECK|CREDIT_CHECK_FAILED|CLOSED");

        assertThat(rows("reference/outcome_value.parquet"))
                .extracting(r -> str(r, "outcomeKey") + "=" + str(r, "category"))
                .contains("loan-origination|7|DECLINED=FAILURE", "account-opening|3|OPENED=SUCCESS",
                        "account-opening|3|ABANDONED=CANCELLED");

        assertThat(rows("reference/dimension.parquet"))
                .extracting(r -> str(r, "workflowType") + "|" + r.get("definitionVersion") + ":" + str(r, "variable")
                        + "->" + str(r, "column") + "(" + str(r, "tier") + ")")
                .contains("loan-origination|7:borrowerId->customerNumber(core)",
                        "account-opening|3:custNo->customerNumber(core)",
                        "loan-origination|7:purpose->loanPurpose(domain)");
    }

    @Test
    void skipsTheRunWhenTheMetadataHasNotChanged() {
        publishReference();
        lake.delete("reference/state.parquet");

        publishReference();

        assertThat(lake.exists("reference/state.parquet"))
                .as("nothing is rewritten while the metadata hash is unchanged").isFalse();
    }

    @Test
    void picksUpANewVersionAndRejectsABrokenDefinitionWithoutStoppingTheOthers() throws Exception {
        Path original = source.dir();
        Path copy = Files.createTempDirectory("metadata-");
        Files.createDirectories(copy.resolve("definitions"));
        Files.copy(original.resolve("catalogue.yaml"), copy.resolve("catalogue.yaml"));
        try (Stream<Path> files = Files.list(original.resolve("definitions"))) {
            for (Path f : files.toList()) {
                Files.copy(f, copy.resolve("definitions").resolve(f.getFileName()));
            }
        }
        String v7 = Files.readString(original.resolve("definitions/loan-origination-v7.yaml"));
        Files.writeString(copy.resolve("definitions/loan-origination-v8.yaml"), v7.replace("version: 7", "version: 8"));
        // Broken: the terminal state is no longer covered by outcome.requiredAt.
        Files.writeString(copy.resolve("definitions/loan-origination-v9.yaml"),
                v7.replace("version: 7", "version: 9").replace("requiredAt: [CLOSED]", "requiredAt: []"));
        try {
            publishReference();
            source.setDir(copy);

            publishReference();

            assertThat(rows("reference/workflow_type.parquet")).extracting(r -> str(r, "definitionKey"))
                    .containsExactlyInAnyOrder("loan-origination|6", "loan-origination|7", "loan-origination|8",
                            "account-opening|3");
            assertThat(registry.metadata().rejected()).containsKey("loan-origination|9");
            assertThat(registry.metadata().rejected().get("loan-origination|9"))
                    .anyMatch(p -> p.contains("not covered by outcome.requiredAt"));
            assertThat(registry.find("loan-origination", 8)).isPresent();
            assertThat(registry.find("loan-origination", 9)).isEmpty();
        } finally {
            source.setDir(original);
            registry.refresh();
        }
    }
}
