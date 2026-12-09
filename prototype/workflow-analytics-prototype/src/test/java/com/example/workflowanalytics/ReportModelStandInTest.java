package com.example.workflowanalytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.example.workflowanalytics.demo.SyntheticProducer;
import com.example.workflowanalytics.demo.SyntheticProducer.Generated;
import com.example.workflowanalytics.demo.SyntheticProducer.Truth;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End to end: synthetic events through all three routes, then the business questions asked of the
 * published files with DuckDB. DuckDB stands in for the Power BI model and is also an independent
 * Parquet reader, so this doubles as a check that the files are readable outside this codebase.
 */
class ReportModelStandInTest extends RouteTestBase {

    static final LocalDate FIRST_DAY = LocalDate.of(2026, 11, 1);

    Generated generated;
    Connection db;

    @BeforeEach
    void runThePipeline() throws Exception {
        publishReference();
        generated = new SyntheticProducer().generate(registry.metadata(),
                new SyntheticProducer.Options(600, FIRST_DAY, 7, 7L, 0.08, 6, 60));
        assertThat(generated.byPartition()).as("events spread over all partitions").hasSize(16);

        // First pass: every partition delivers only the first 70% of its events, then compaction runs.
        generated.byPartition().forEach((p, events) -> pump.drain(p, events.subList(0, events.size() * 7 / 10), 50, 3));
        compact();
        // Checkpoints are lost. Partitions 0-3 replay everything with different batch boundaries (duplicates);
        // the others deliver only their remaining 30% (late events for days that are already compacted).
        pump.reset();
        generated.byPartition().forEach((p, events) -> pump.drain(p,
                p < 4 ? events : events.subList(events.size() * 7 / 10, events.size()), 37, 3));
        compact();

        db = DriverManager.getConnection("jdbc:duckdb:");
        try (Statement s = db.createStatement()) {
            String root = LAKE.toString();
            s.execute("CREATE VIEW transitions AS SELECT * FROM read_parquet('" + root
                    + "/reporting/*/*/part-*.parquet', hive_partitioning = true, union_by_name = true)");
            for (String table : List.of("state", "transition", "outcome_value", "workflow_type", "dimension")) {
                s.execute("CREATE VIEW ref_" + table + " AS SELECT * FROM read_parquet('" + root + "/reference/"
                        + table + ".parquet')");
            }
            // One row per workflow, the way the report model derives it from the transitions.
            s.execute("""
                    CREATE VIEW workflow AS
                    SELECT controlRecordId,
                           any_value(workflowType)      AS workflowType,
                           any_value(definitionVersion) AS definitionVersion,
                           any_value(domain)            AS domain,
                           epoch_ms(min(eventTimestamp)) AS startedMs,
                           max(outcome)                 AS outcome,
                           max(customerNumber)          AS customerNumber,
                           max(channel)                 AS channel
                    FROM transitions GROUP BY controlRecordId""");
        }
    }

    @AfterEach
    void close() throws Exception {
        db.close();
    }

    private long count(String sql) throws Exception {
        try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void everyEventArrivesExactlyOnceDespiteReplaysAndLateDelivery() throws Exception {
        assertThat(count("SELECT count(*) FROM transitions")).isEqualTo(generated.totalEvents());
        assertThat(count("SELECT count(DISTINCT eventId) FROM transitions")).isEqualTo(generated.totalEvents());
        assertThat(count("SELECT count(*) FROM workflow")).isEqualTo(generated.workflows().size());
        assertThat(lake.list("landing")).isEmpty();
        assertThat(lake.list("quarantine")).isEmpty();
        // Every domain and day has its folder of partition files, and nothing else is there.
        assertThat(count("SELECT count(DISTINCT (domain, eventDate)) FROM transitions"))
                .isEqualTo(lake.list("reporting").stream().map(p -> p.substring(0, p.lastIndexOf('/'))).distinct().count());
        assertThat(lake.list("reporting")).allMatch(p -> p.matches(".*/part-\\d\\d\\.parquet"));
    }

    @Test
    void answersHowManyWorkflowsOfATypeStartedInAPeriod() throws Exception {
        Instant cutoff = FIRST_DAY.plusDays(3).atStartOfDay().toInstant(ZoneOffset.UTC);
        long expected = generated.workflows().stream()
                .filter(t -> t.workflowType().equals("loan-origination") && !t.started().isBefore(cutoff)).count();

        long actual = count("SELECT count(*) FROM workflow WHERE workflowType = 'loan-origination' AND startedMs >= "
                + cutoff.toEpochMilli());

        assertThat(expected).isPositive();
        assertThat(actual).isEqualTo(expected);
    }

    @Test
    void answersHowManyWorkflowsWithAnAttributeEndedInAnOutcome() throws Exception {
        long expected = generated.workflows().stream()
                .filter(t -> t.workflowType().equals("loan-origination") && "BROKER".equals(t.attributes().get("channel"))
                        && "DECLINED".equals(t.outcome()))
                .count();

        long actual = count("SELECT count(*) FROM workflow WHERE workflowType = 'loan-origination' "
                + "AND channel = 'BROKER' AND outcome = 'DECLINED'");

        assertThat(expected).isPositive();
        assertThat(actual).isEqualTo(expected);

        long inProgress = generated.workflows().stream().filter(t -> t.outcome() == null).count();
        assertThat(count("SELECT count(*) FROM workflow WHERE outcome IS NULL")).isEqualTo(inProgress);
    }

    @Test
    void findsOneCustomersWorkflowsAcrossDomainsThroughTheCoreColumns() throws Exception {
        Map<Object, List<Truth>> byCustomer = generated.workflows().stream()
                .collect(Collectors.groupingBy(t -> t.attributes().get("customerNumber")));
        Map.Entry<Object, List<Truth>> customer = byCustomer.entrySet().stream()
                .filter(e -> e.getValue().stream().map(Truth::domain).distinct().count() == 2).findFirst().orElseThrow();

        long workflows = count("SELECT count(*) FROM workflow WHERE customerNumber = '" + customer.getKey() + "'");
        long domains = count("SELECT count(DISTINCT domain) FROM workflow WHERE customerNumber = '"
                + customer.getKey() + "'");

        assertThat(workflows).isEqualTo(customer.getValue().size());
        assertThat(domains).isEqualTo(2);
    }

    @Test
    void findsSlaBreachesByJoiningTimeInStateToTheStateTable() throws Exception {
        long actual = count("""
                SELECT count(*) FROM transitions t JOIN ref_state s ON t.fromStateKey = s.stateKey
                WHERE t.timeInFromStateMs > s.slaMs""");

        assertThat(generated.slaBreaches()).isPositive();
        assertThat(actual).isEqualTo(generated.slaBreaches());
    }

    @Test
    void findsTransitionsTheDefinitionDoesNotAllow() throws Exception {
        long actual = count("SELECT count(*) FROM transitions t ANTI JOIN ref_transition d USING (transitionKey)");

        assertThat(generated.invalidTransitions()).isPositive();
        assertThat(actual).isEqualTo(generated.invalidTransitions());
    }

    @Test
    void classifiesOutcomesThroughTheOutcomeTable() throws Exception {
        long expected = generated.workflows().stream().filter(t -> "REJECTED".equals(t.outcome())
                || "DECLINED".equals(t.outcome())).count();

        long actual = count("""
                SELECT count(*) FROM workflow w
                JOIN ref_outcome_value o
                  ON o.outcomeKey = w.workflowType || '|' || w.definitionVersion || '|' || w.outcome
                WHERE o.category = 'FAILURE'""");

        assertThat(actual).isEqualTo(expected);
    }

    @Test
    void writesTypesAndColumnsAnIndependentReaderUnderstands() throws Exception {
        List<String> lending = describe("reporting/domain=lending/*/part-*.parquet");
        List<String> onboarding = describe("reporting/domain=onboarding/*/part-*.parquet");

        assertThat(lending).contains("eventTimestamp:TIMESTAMP WITH TIME ZONE", "timeInFromStateMs:BIGINT",
                "definitionVersion:INTEGER", "customerNumber:VARCHAR", "amount:BIGINT", "product:VARCHAR");
        assertThat(onboarding).contains("customerNumber:VARCHAR", "kycLevel:VARCHAR")
                .noneMatch(c -> c.startsWith("product:") || c.startsWith("amount:"));
        // The core columns come first and in the same order in both domains.
        int core = lending.indexOf("channel:VARCHAR") + 1;
        assertThat(onboarding.subList(0, core)).isEqualTo(lending.subList(0, core));
    }

    private List<String> describe(String glob) throws Exception {
        List<String> columns = new ArrayList<>();
        try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery(
                "DESCRIBE SELECT * FROM read_parquet('" + LAKE + "/" + glob + "', hive_partitioning = false)")) {
            while (rs.next()) {
                columns.add(rs.getString(1) + ":" + rs.getString(2));
            }
        }
        return columns;
    }
}
