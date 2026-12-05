# PoC Design Specification: Workflow Transition Analytics & Angular Power BI Container

**Status:** Draft v3 / PoC Specification — Power BI read path verified on a real tenant (2026-12-04/05)  
**Supersedes:** v2 (Power BI replaced by a stand-in), v1 (step-event model, single ingestion route)  
**Target Scale:** ~1,000 workflows/day (90-day rolling window = ~90,000 workflows / ~1–3M transition rows)  
**Primary Stack:** Azure Event Hubs (16 partitions), Azure Cosmos DB, Spring Boot + Apache Camel (three routes), ADLS Gen2 (plain Parquet), Power BI Pro, Angular (`powerbi-client-angular` + `@azure/msal-browser`)

Items marked **[PROPOSED]** are design proposals that are not yet agreed. Items marked **[VERIFY]** are assumptions the prototype must confirm. Items marked **[VERIFIED]** were confirmed against Power BI Desktop and the Power BI Service; the evidence is in [`power-bi-result.md`](../power-bi-result.md) and the working scripts in [`power-query.md`](../power-query.md).

---

## 1. Executive Summary & Objectives

The goal of this Proof of Concept (PoC) is to deliver 90-day workflow reporting inside our custom Angular web application, without scanning the operational Cosmos DB for reporting.

Each workflow is a state machine. Every state transition produces one control record event. The pipeline lands those transitions as lean Parquet, and our workflow definitions supply the meaning: states, outcomes, SLA thresholds and the attributes worth slicing by.

### Business questions the PoC must answer
1. How many workflows of type *x* did we run over the last *n* days?
2. How many workflows with attribute *x* resulted in outcome *y*?
3. Where do workflows wait (time in state), and which states breach their SLA?

### Key Design Principles
1. **Three Camel routes, one Spring Boot app.** Ingestion, Compaction and Reference. No Spark and no additional data platform in Phase 1.
2. **Hot/warm separation.** Cosmos DB remains the operational log holding the full payload. Parquet holds only flat, declared analytical columns.
3. **Metadata-driven meaning.** Outcomes, terminal states, SLA thresholds and extractable attributes are declared in the workflow definition YAML, not hard-coded in the pipeline or in report formulas.
4. **Macro-to-micro UX.** Users select a workflow in an embedded Power BI visual and see its live transition timeline from Cosmos DB.
5. **Portable layout.** Hive-partitioned Parquet (`domain=…/eventDate=YYYY-MM-DD/`) and reference tables carry forward to Synapse Serverless SQL or Microsoft Fabric. The semantic model does not carry forward unchanged (see section 12).

---

## 2. High-Level Architecture

```text
                          ┌────────────────────────────────────────────────────────────────────┐
                          │ OPERATIONAL LOG (existing, unchanged)                              │
                          │ ┌──────────────────────┐  single-partition query by controlRecordId │
                       ┌──┼►│ Azure Cosmos DB      ├──────────────(backend API)──────────┐    │
                       │  │ │ one doc per event    │                                     │    │
                       │  │ └──────────────────────┘                                     │    │
┌───────────────────┐  │  └──────────────────────────────────────────────────────────────┼────┘
│ Azure Event Hubs  ├──┤                                                                 ▼
│ 16 partitions     │  │  ┌─────────────────┐   ┌──────────────────────────┐   ┌──────────────────┐
│ key:              │  └─►│ ① Ingestion     ├──►│ ADLS Gen2                │   │ Angular UI       │
│ controlRecordId   │     └────────▲────────┘   │  landing/                │   │ ┌──────────────┐ │
└───────────────────┘              │            │     │                    │   │ │ Power BI     │ │
                          what to extract       │     ▼ ② Compaction       │   │ │ report       │ │
                                   │            │  reporting/ ─────────────┼─┐ │ └──────┬───────┘ │
┌───────────────────┐     ┌────────┴────────┐   │                          │ │ │  dataSelected    │
│ Metadata resource ├────►│ ③ Reference     ├──►│  reference/ ─────────────┼─┤ │ ┌──────▼───────┐ │
│ server (YAML)     │     └─────────────────┘   └──────────────────────────┘ │ │ │ Timeline     │ │
└───────────────────┘                                                        │ │ │ drawer       │ │
                                                  ┌──────────────────────┐   │ │ └──────────────┘ │
                                                  │ Power BI model       │◄──┘ └────────▲─────────┘
                                                  │ (Import mode)        ├──────────────┘
                                                  └──────────────────────┘
```

---

## 3. Keys & Event Model

| Concept | Field | Notes |
| :--- | :--- | :--- |
| Workflow identity | `controlRecordId` | Shared by every event of one workflow. Partition key in Event Hubs and in Cosmos DB. Drill-through key from Power BI. |
| Event identity | `id` (Parquet: `eventId`) | Unique per event. Cosmos document id within the `controlRecordId` partition. Deduplication key. |

Consequences:

*   Because Event Hubs is partitioned by `controlRecordId`, all events for one workflow arrive in order on one partition.
*   Reading a whole workflow from Cosmos is a **single-partition query** on `controlRecordId`, not a point read. A point read needs both `id` and `controlRecordId` and returns one event.

### 3.1 Control record event (illustrative)

```json
{
  "id": "evt-7f3a91",
  "controlRecordId": "CR-90412",
  "workflowType": "loan-origination",
  "definitionVersion": 7,
  "eventType": "CREDIT_CHECK_FAILED",
  "fromState": "CREDIT_CHECK",
  "toState": "MANUAL_REVIEW",
  "enteredFromStateAt": "2026-12-04T09:12:03Z",
  "timestamp": "2026-12-04T09:12:06Z",
  "variables": { "productCode": "HELOC", "salesChannel": "BROKER", "decisionResult": null },
  "payload": { }
}
```

### 3.2 Producer changes **[PROPOSED]**

1. Carry `definitionVersion`, and both `fromState` and `toState`, on every event.
2. Carry `enteredFromStateAt`, so time in state needs no lookup of an earlier event (which may sit in another day's file).
3. Include the current value of every declared analytics variable (section 5) on every event. This removes carry-forward logic from the pipeline and stops attributes ageing out of the 90-day window.

---

## 4. Analytical Parquet Schema (`TransitionRow`)

One row per state transition.

| Column Name | Parquet Type | Role | Notes |
| :--- | :--- | :--- | :--- |
| `eventId` | `STRING` | Deduplication key | Kept in Parquet; **dropped in Power Query**. |
| `controlRecordId` | `STRING` | Workflow key, drill-through key | Passed from Power BI to Angular on `dataSelected`. |
| `workflowType` | `STRING` | Dictionary encoded | Stamped on every row. |
| `definitionVersion` | `INT32` | Version of the state machine | Joins history to the right definition. |
| `eventType` | `STRING` | Dictionary encoded | Workflow-specific event that caused the transition. |
| `fromState`, `toState` | `STRING` | Dictionary encoded | The transition. `fromState` is null on the first transition. |
| `fromStateKey`, `toStateKey` | `STRING` | Join keys | `workflowType\|definitionVersion\|state`. Power BI relationships are single-column; `fromStateKey` joins to `State` for SLA. |
| `transitionKey` | `STRING` | Join key | `workflowType\|definitionVersion\|fromState\|eventType\|toState`, joins to `TransitionDefinition`. |
| `eventTimestamp` | `TIMESTAMP(MILLIS, isAdjustedToUTC=true)` | Min/max footer stats | **[VERIFIED]** Power Query reads it as `datetimezone` (+00:00); the M script normalises it to a UTC `datetime`. |
| `timeInFromStateMs` | `INT64` | Measure | `timestamp − enteredFromStateAt`. Null on the first transition. |
| `outcome` | `STRING` | Declared outcome variable | Null until resolved; `UNKNOWN` when required but missing or unlisted. |
| `qualityFlag` | `STRING` | Data quality | For example `MISSING_OUTCOME`, `UNLISTED_OUTCOME`, `UNKNOWN_DEFINITION`. |
| catalogue columns | typed | Declared dimensions | From the shared column catalogue (section 5.3). Prototype: core `customerNumber`, `channel` on every domain; lending `product`, `loanPurpose`, `amount` (`INT64`); onboarding `kycLevel`, `branch`. |
| `domain` | folder | **Partition** | `domain=<lending\|onboarding>`, parsed from the path in Power Query. Files in different domains carry different catalogue columns. |
| `eventDate` | folder | **Partition** | `YYYY-MM-DD`, derived from `eventTimestamp`, parsed from the path in Power Query. |

Folder layout: `reporting/domain=<domain>/eventDate=YYYY-MM-DD/day.parquet`. **[VERIFIED]** The ADLS Gen2 connector returns the folder path URL-escaped (`domain%3Dlending/eventDate%3D2026-11-28/`), so Power Query must decode `%3D` before parsing.

---

## 5. Workflow Definition Contract (`analytics` block) **[PROPOSED]**

Outcomes are resolved inside the workflow and held in a process variable; one terminal state can carry several outcomes. The definition must therefore declare which variable holds the outcome and which variables are reportable. Nothing undeclared leaves Cosmos DB.

Field names below are a proposal and should be aligned with our existing YAML conventions.

### 5.1 Example

```yaml
workflow:
  type: loan-origination
  version: 7

analytics:
  outcome:
    variable: decisionResult        # process variable that holds the resolved outcome
    requiredAt: [CLOSED]            # terminal states where it must be set
    values:
      APPROVED:  { category: SUCCESS }
      DECLINED:  { category: FAILURE }
      WITHDRAWN: { category: CANCELLED }

  dimensions:
    - variable: productCode
      column: product               # column name from the shared catalogue
      type: string
      availableFrom: INTAKE         # state after which it is expected to be set
      mutable: false
    - variable: salesChannel
      column: channel
      type: string
      availableFrom: INTAKE
      mutable: true                 # latest value wins
```

State-level metadata (initial and terminal flags, SLA threshold per state) is also required from the definition.

### 5.2 How extraction is guaranteed: three checkpoints

1. **Definition publish (lint).** Reject a definition that has no `analytics.outcome`, names a variable the workflow does not declare, leaves a terminal state out of `requiredAt`, or uses a column that is not in the catalogue.
2. **Event emit (producer).** The engine includes the current value of every declared variable on every transition event.
3. **Ingest (Route 1).** The extractor resolves the definition by type and version and copies exactly the declared variables. A terminal transition with a missing or unlisted outcome is still written, with `outcome = UNKNOWN` and a `qualityFlag`.

### 5.3 Shared column catalogue

Dimensions map to column names from one shared catalogue, so two workflow types that both have a product use the same `product` column. The Parquet schema and the Power BI slicers change only when the catalogue changes.

### 5.4 Open decisions

*   Owner of the column catalogue (suggested home: the metadata resource server).
*   A flag for variables that may hold personal data, enforced by the lint step.
*   Rule when a mutable attribute changes mid-workflow (proposed: latest value wins on the workflow table).

---

## 6. Camel Routes

All three routes run in one Spring Boot application.

### 6.1 Dependencies
*   `camel-azure-eventhubs-starter`
*   `camel-jackson-starter` (JSON and YAML)
*   `camel-parquet-avro-starter`
*   `camel-azure-storage-datalake-starter`
*   `camel-quartz-starter`, `camel-http-starter`
*   A distributed lock (for example ShedLock) for the scheduled routes

### 6.2 Route 1 — Ingestion (events → `landing/`)

*   **Source:** dedicated `analytics` consumer group, all 16 partitions.
*   **Transformation:** resolve the definition for `workflowType` + `definitionVersion`; copy declared variables to catalogue columns; drop the payload.
*   **Aggregation:** `aggregate()` keyed by **Event Hubs partition id + `eventDate`**, with `completionSize(5000)` and `completionInterval(900_000)` (15 minutes).
    *   `completionInterval`, not `completionTimeout`: the timeout is an inactivity timer and never fires in a steady stream.
*   **Target path:** `landing/eventDate=YYYY-MM-DD/partition=NN/part-<id>.parquet`
*   **Checkpointing:** auto-checkpointing disabled. Because each file holds one partition's events, a successful upload advances exactly that partition's checkpoint **[VERIFY: manual checkpoint support in the Camel component, or a custom processor]**.
*   **Guarantee:** at-least-once. A crash or partition rebalance can replay events; Route 2 removes the duplicates.
*   **Checkpoint store:** a blob container for Event Hubs checkpoints.

### 6.3 Route 2 — Compaction (`landing/` → `reporting/`)

*   **Schedule:** hourly (Quartz), guarded by a run lock so only one instance compacts.
*   **Selection:** days past a grace period, plus any already-compacted day that has new late files in `landing/`.
*   **Process per day:** read the landing files and the existing `day.parquet` (if any); deduplicate on `eventId`; write one file to a temporary path; rename to `reporting/domain=<domain>/eventDate=YYYY-MM-DD/day.parquet`; delete the compacted landing files only after the rename succeeds.
*   **Compression:** ZSTD. **[VERIFIED]** Power BI Desktop and the Power BI Service read parquet-mr 1.18.2 ZSTD files unchanged; the Snappy fallback (`parquet.compression`) is not needed.
*   **Result:** 90 days = 90 complete files. Power BI reads only `reporting/` and `reference/`.
*   **Notes:** a day (~10–30k rows) is read into memory. The rename may need a small bean calling the Azure SDK directly **[VERIFY]**.

### 6.4 Route 3 — Reference (workflow YAML → `reference/`)

*   **Source:** workflow definitions from the metadata resource server, polled on a timer; the run is skipped when nothing changed (ETag or content hash).
*   **Process:** parse YAML, validate (same rules as the publish lint), flatten into tables, write each as a whole snapshot using temp-then-rename.
*   **Every definition version is kept**, so a definition change never reinterprets history.

| Table | One row per | Carries |
| :--- | :--- | :--- |
| `workflow_type` | type, version | Display name, BPMN process id |
| `state` | type, version, state | `stateKey`, initial and terminal flags, SLA threshold |
| `transition` | type, version, from-state, event type | To-state |
| `outcome_value` | type, version, value | Category: `SUCCESS`, `FAILURE`, `CANCELLED` |
| `dimension` | type, version, variable | Catalogue column, tier (`core` or `domain`), type. Written by the prototype; not yet loaded into the model. |

---

## 7. Power BI Semantic Model (Phase 1 PoC)

*   **Connection:** native **Azure Data Lake Storage Gen2** connector to `…/reporting/` and `…/reference/`.
*   **Storage mode:** **Import** (Power BI Pro: 1 GB per model, 8 scheduled refreshes/day). Model size is to be measured in the prototype.
*   **Network path:** how the Power BI Service reaches the storage account (firewall rules, gateway) is defined in our Terraform. **[VERIFIED]** With public network access enabled, the Service reaches the account directly; no gateway is needed.
*   **Authentication:** shared key is disabled on the storage account, so the connector uses Entra ID only (**Organizational account** in Desktop, **OAuth2** in the Service). Each folder (`/poc/reporting/`, `/poc/reference/`) is a separate data source and needs its own credential. **[VERIFIED]**
*   **Power Query hygiene:**
    *   Decode `%3D` in `[Folder Path]`, then parse `domain` and `eventDate` (`yyyy-MM-dd`) from it.
    *   Filter to the last 90 days on the `eventDate` folder path before expanding files.
    *   Drop `eventId`.
    *   Tolerate missing columns when combining files. **[VERIFIED]** for the two domains, whose files have different catalogue columns: `Table.Combine` fills the absent columns with null. The script re-asserts column types afterwards as a safeguard.
*   **Relationships:** Power BI auto-detects wrong relationships on `definitionVersion` alone, which also deactivate `Workflow → OutcomeValue`. Turn off relationship autodetect for this file and create the four relationships in [`power-query.md`](../power-query.md) by hand.

### 7.1 Tables

| Table | Grain | Source |
| :--- | :--- | :--- |
| `Transitions` | One row per event | `reporting/` |
| `Workflow` | One row per `controlRecordId` | Derived in Power Query by grouping `Transitions`: type, version, started, last updated, current state, outcome, catalogue attributes |
| `State`, `TransitionDefinition`, `OutcomeValue`, `WorkflowType` | Reference | `reference/` |
| `Date` | Day | Generated (not yet built in the prototype model) |

`Workflow` relates one-to-many to `Transitions`. A workflow whose current state is not terminal is **in progress**.

**[VERIFIED]** On the sample (1,292 transitions, 500 workflows) every table loads, `Transitions` and `Workflow` have the expected row counts, and the measures `Workflows`, `Workflows In Progress`, `Failed Workflows`, `Failure Rate`, `Avg Time In State (min)` and `SLA Breaches` match values computed independently from the files. `Unresolved outcomes` and `Invalid transitions` are not built yet.

### 7.2 Measures

| Question | Measure |
| :--- | :--- |
| Workflows of type *x* over the last *n* days | Count of `Workflow` rows, filtered by type and date (start date by default; completion date also available) |
| Workflows with attribute *x* resulting in outcome *y* | Count of `Workflow` rows, filtered on a catalogue column and `outcome` |
| Where workflows wait | Average `timeInFromStateMs` by state |
| SLA breaches | Transitions where time in state exceeds the state's threshold |
| Failure rate | Workflows whose outcome category is `FAILURE` over completed workflows |
| Unresolved outcomes | Terminal workflows with `outcome = UNKNOWN` |
| Invalid transitions | Transitions with no match in `TransitionDefinition` |

---

## 8. Angular UI Container Specification

### 8.1 Packages & Authentication (PoC)
*   **Packages:** `powerbi-client-angular`, `powerbi-client`, `@azure/msal-browser` (`@azure/msal-angular` optional, for a route guard and HTTP interceptor).
*   **Auth model (PoC):** **Embed for your organization (User Owns Data)**. Users sign in via Entra ID (MSAL); Angular acquires a token with scope `https://analysis.windows.net/powerbi/api/Report.Read.All`. Viewers need Power BI Pro licences.

### 8.2 Component Architecture
```text
src/app/features/workflow-analytics/
├── workflow-analytics.component.ts      # Container: hosts report + timeline drawer
├── workflow-analytics.component.html    # Split layout
├── report-host/                         # Interface over the report: real <powerbi-report> or PoC stub
├── services/
│   ├── powerbi-auth.service.ts          # MSAL token for the Power BI API
│   └── workflow-timeline.service.ts     # Backend REST call: all events for a controlRecordId
└── models/
    └── workflow-timeline.model.ts       # Transition events for one workflow
```

### 8.3 Two-Way Event Wiring
```typescript
eventHandlers = new Map([
  ['dataSelected', (event: any) => {
    const controlRecordId = event?.detail?.dataPoints?.[0]?.identity?.find(
      (id: any) => id.target?.column === 'controlRecordId'
    )?.equals;

    if (controlRecordId) {
      // Backend runs a single-partition Cosmos query for this workflow
      this.loadTimeline(controlRecordId);
    }
  }]
]);
```

*   `dataSelected` only returns columns present in the selected visual. Drill-through therefore works from a visual that includes `controlRecordId` (the workflow table), not from an aggregated chart.
*   The drawer shows the workflow's **transition timeline** (event, from-state → to-state, time in state, outcome), not a single JSON document.

### 8.4 Programmatic Filtering (Angular → Power BI)
Apply a `BasicFilter` via `report.updateFilters(models.FiltersOperations.Replace, [filter])` on `controlRecordId`, `workflowType` or a state, and hide the native filter pane.

### 8.5 Prototype status
A minimal embed app is in [`powerbi-embed/`](../powerbi-embed/) (Angular 22, `powerbi-client-angular` 6.0.3, `@azure/msal-browser` 5.31).

*   **App registration:** `workflow-analytics-poc-spa` (single tenant, SPA redirect `http://localhost:4200`, no secret). Its only permission is delegated Power BI `Report.Read.All`, which users can consent to themselves; no admin consent is needed.
*   **Sign-in:** a full-page redirect to Microsoft, then `acquireTokenSilent`. The app uses `@azure/msal-browser` directly; `@azure/msal-angular` is installed for when a route guard and HTTP interceptor are wanted.
*   **Embedding:** the app reads the embed URL from the Power BI REST API (`GET /v1.0/myorg/reports/{id}`) instead of building it by hand, then embeds with `tokenType: Aad`.
*   **Wiring:** `loaded`, `rendered`, `error` and `dataSelected` are logged; a workflow-type selector applies the 8.4 filter. The current report has no visual with `controlRecordId`, so the drill-through in 8.3 needs a workflow-level table page first.
*   **Who signs in:** the Power BI user who can see the report, not an Azure admin. Storage permissions are irrelevant to the viewer, because the semantic model reads the lake with its own stored credentials.
*   **Status:** the build and unit tests pass, and the app reaches the Entra sign-in page with the right client and scope. Rendering the report after sign-in is **not yet confirmed**.

---

## 9. Security & Non-Functional Requirements

*   **RBAC:** the app's managed identity needs `Storage Blob Data Contributor` on the ADLS Gen2 container and the checkpoint container, and `Azure Event Hubs Data Receiver` on the hub.
*   **Power BI data access:** the identity the semantic model uses needs `Storage Blob Data Reader` on the container. With shared key disabled, control-plane roles (`Storage Account Contributor`, subscription `Owner`) give no file access. **[VERIFIED]**
*   **Refresh credential:** the PoC refreshes with a user's OAuth2 sign-in, which expires. For scheduled refresh in production, use a service principal or workspace identity with `Storage Blob Data Reader`.
*   **Cosmos isolation:** Power BI has no network or credential access to Cosmos DB. Only the authenticated backend API queries it, always scoped to one `controlRecordId` partition.
*   **Data minimisation:** only variables declared in the `analytics` block reach the lake and Power BI.
*   **Production auth upgrade:** for unlicensed or external users, switch to **Embed for your customers (App Owns Data)** with a service principal and an Embedded or Fabric capacity.

---

## 10. Feasibility Prototype

The pipeline is built for real. v2 replaced Power BI with a stand-in because no tenant was available; a tenant is now available, and the Power BI read path has been tested against it (section 10.3). The stand-ins in 10.2 remain useful for automated tests.

### 10.1 Built for real
*   All three Camel routes in one Spring Boot app.
*   A real ADLS Gen2 account.
*   Event Hubs emulator with 16 partitions, keyed by `controlRecordId`.
*   A stub metadata resource server with sample definitions, including two versions of one workflow.
*   A synthetic producer that walks the definitions, with duplicates, late events and invalid transitions injected.

### 10.2 Stood in
*   **Power BI model:** DuckDB over `reporting/` and `reference/`, with the section 7.2 measures written as SQL.
*   **Embedded report:** an Angular stub implementing the same `dataSelected` payload shape and filter call.
*   **Cosmos DB:** a mock API or the emulator behind the timeline drawer.

Not covered by the stand-in: scheduled refresh behaviour, licensing, and MSAL sign-in for embedding. The first and last are now partly covered by 10.3.

### 10.3 Confirming Power BI can read the files
1. **Automated:** a conservative Parquet profile (flat schema, UTC millisecond or microsecond timestamps), read back in CI by several independent readers.
2. **Real engine — [VERIFIED] 2026-12-04.** The sample lake (16 day files across two domains, 5 reference files, ZSTD) was loaded from ADLS Gen2 in Power BI Desktop. Every query loaded and every check passed; no change to the Parquet files was needed. Changes to the M scripts: decode `%3D` in folder paths, normalise `eventTimestamp` to UTC, re-assert types after combining, and replace the auto-detected relationships.
3. **Real service — [VERIFIED] 2026-12-04.** Published to My workspace. With OAuth2 credentials on both data sources, an on-demand refresh completed in about 6 seconds without a gateway, and the report showed the same totals. Scheduled refresh was not tested.
4. **Embedding — in progress.** See section 8.5.

### 10.4 Acceptance tests

| Area | Test |
| :--- | :--- |
| Route 1 | Kill an instance mid-batch; after compaction, row count equals events sent. |
| Route 1 | Run two instances and force a rebalance; no loss, duplicates removed. |
| Route 2 | Inject duplicates and late events; 90 files with exact counts; a concurrent reader never sees a partial file. |
| Route 3 | Publish two versions of one workflow; history under the old version keeps its meaning. |
| Model | Both business questions return the counts the producer generated. |
| Schema | Add a catalogue column mid-run; old and new files combine. |

---

## 11. Open Items

*   Confirm the three producer changes (section 3.2).
*   Provide a sample workflow definition YAML to align the parser and field names.
*   Confirm whether definitions already hold outcome categories and SLA thresholds.
*   Name the first three to five attributes to slice by.
*   Decide the catalogue owner and the personal-data flag (section 5.4).
*   ~~Decide where the prototype code lives.~~ This repository (`workflowanalytics`).
*   Confirm the embedded report renders after sign-in, and add a workflow-level table page with `controlRecordId` for drill-through (section 8.5).
*   Move the report from My workspace to a shared workspace, and confirm viewers' Power BI licences (Pro or PPU for user-owns-data).
*   Replace the user OAuth2 refresh credential with a service principal or workspace identity, then test scheduled refresh.
*   Build the `Date` table and the `Unresolved outcomes` and `Invalid transitions` measures.
*   The 90-day filter is relative to today, so a fixed sample stops loading after 90 days; regenerate the sample or parameterise the window for demos.

---

## 12. Roadmap

| Phase | Storage & Ingestion | Power BI Mode | Impact |
| :--- | :--- | :--- | :--- |
| **Phase 1: PoC** | Three Camel routes → ADLS Gen2 plain Parquet (`reporting/`, `reference/`) | Import (Pro) | Build Angular container and timeline drawer |
| **Phase 2: Optional** | Same routes and files; add Synapse Serverless SQL views | Import or DirectQuery | Angular unchanged; model re-pointed at views |
| **Phase 3: Fabric** | Convert Parquet folders to Delta; Cosmos DB mirroring to OneLake | Direct Lake | Angular unchanged; **semantic model rebuilt for Direct Lake and reports rebound**; compaction route can be retired |
