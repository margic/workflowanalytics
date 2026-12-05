package com.example.workflowanalytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.example.workflowanalytics.metadata.Catalogue;
import com.example.workflowanalytics.metadata.DefinitionLint;
import com.example.workflowanalytics.metadata.MetadataSource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DefinitionLintTest {

    static Catalogue catalogue;
    static String valid;
    final DefinitionLint lint = new DefinitionLint();

    @BeforeAll
    static void load() throws Exception {
        catalogue = MetadataSource.parseCatalogue(Files.readAllBytes(Path.of("metadata/catalogue.yaml")));
        valid = Files.readString(Path.of("metadata/definitions/loan-origination-v7.yaml"));
    }

    private List<String> check(String yaml) throws Exception {
        return lint.check(catalogue, MetadataSource.parse(yaml.getBytes()));
    }

    @Test
    void acceptsTheSampleDefinitions() throws Exception {
        assertThat(check(valid)).isEmpty();
        assertThat(check(Files.readString(Path.of("metadata/definitions/loan-origination-v6.yaml")))).isEmpty();
        assertThat(check(Files.readString(Path.of("metadata/definitions/account-opening-v3.yaml")))).isEmpty();
        assertThat(lint.checkCatalogue(catalogue)).isEmpty();
    }

    @Test
    void requiresAnOutcomeVariable() throws Exception {
        assertThat(check(valid.replace("variable: decisionResult", "note: none")))
                .anyMatch(p -> p.contains("analytics.outcome.variable is required"));
    }

    @Test
    void requiresEveryTerminalStateToBeCoveredByTheOutcome() throws Exception {
        assertThat(check(valid.replace("requiredAt: [CLOSED]", "requiredAt: [UNDERWRITING]")))
                .anyMatch(p -> p.contains("terminal state 'CLOSED' is not covered"));
    }

    @Test
    void rejectsAColumnThatIsNotInTheCatalogueForThatDomain() throws Exception {
        // kycLevel belongs to onboarding, not lending.
        assertThat(check(valid.replace("column: loanPurpose", "column: kycLevel")))
                .anyMatch(p -> p.contains("'kycLevel' is not in the core or 'lending' catalogue"));
    }

    @Test
    void rejectsATypeThatDisagreesWithTheCatalogue() throws Exception {
        assertThat(check(valid.replace("column: amount,         type: long", "column: amount, type: string")))
                .anyMatch(p -> p.contains("'amount' is long in the catalogue"));
    }

    @Test
    void requiresRequiredCoreColumnsToBeMapped() throws Exception {
        assertThat(check(valid.replace("column: customerNumber", "column: product").replace(
                "- { variable: productCode,     column: product,        type: string }", "")))
                .anyMatch(p -> p.contains("required core column 'customerNumber' is not mapped"));
    }

    @Test
    void rejectsUnknownStatesCategoriesAndDomains() throws Exception {
        assertThat(check(valid.replace("to: MANUAL_REVIEW", "to: LIMBO")))
                .anyMatch(p -> p.contains("unknown state"));
        assertThat(check(valid.replace("category: FAILURE", "category: MEH")))
                .anyMatch(p -> p.contains("needs a category"));
        assertThat(check(valid.replace("domain: lending", "domain: gardening")))
                .anyMatch(p -> p.contains("domain 'gardening' is not in the catalogue"));
    }

    @Test
    void rejectsACatalogueColumnThatClashesWithABuiltInColumn() throws Exception {
        Catalogue clash = MetadataSource.parseCatalogue(
                "core:\n  - { column: outcome, type: string }\ndomains: {}\n".getBytes());
        assertThat(lint.checkCatalogue(clash)).anyMatch(p -> p.contains("clashes with a built-in column"));
    }
}
