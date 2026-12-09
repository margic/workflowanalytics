# PoC Design Specification: Workflow Transition Analytics & Angular Power BI Container

**Status:** Draft v4 / PoC Specification — end-to-end prototype running: Event Hubs emulator → Camel routes → ADLS Gen2 → Power BI → Angular drill-down to Cosmos; a 90-day simulation scenario played through the same pipeline (2026-12-05)  
**Supersedes:** v3 (Power BI read path verified, embed not yet rendered), v2 (Power BI replaced by a stand-in), v1 (step-event model, single ingestion route)  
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

Folder layout: `reporting/domain=<domain>/eventDate=YYYY-MM-DD/part-NN.parquet`, one file per Event Hubs partition (`NN`). Lakes written before this change hold one `day.parquet` per folder; the model reads both. **[VERIFIED]** The ADLS Gen2 connector returns the folder path URL-escaped (`domain%3Dlending/eventDate%3D2026-11-28/`), so Power Query must decode `%3D` before parsing.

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
*   **Process per day and partition:** read that partition's landing files and its existing `part-NN.parquet` (if any); deduplicate on `eventId`; write one file to a temporary path; rename to `reporting/domain=<domain>/eventDate=YYYY-MM-DD/part-NN.parquet`; delete the compacted landing files only after the rename succeeds. An event always arrives on the same partition (events are keyed by `controlRecordId`), so deduplicating within a partition is enough. A run rewrites only the partitions that received events.
*   **Compression:** ZSTD. **[VERIFIED]** Power BI Desktop and the Power BI Service read parquet-mr 1.18.2 ZSTD files unchanged; the Snappy fallback (`parquet.compression`) is not needed.
*   **Result:** 90 days = up to 90 × 16 complete files per domain. Power BI reads only `reporting/` and `reference/`.
*   **Notes:** one partition's share of a day (about a sixteenth of ~10–30k rows) is read into memory. The rename may need a small bean calling the Azure SDK directly **[VERIFY]**.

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

### 6.5 As built in the prototype

The prototype keeps the three routes but differs from 6.1–6.3 in how events reach Route 1. The code is in [`prototype/workflow-analytics-prototype/`](../prototype/workflow-analytics-prototype/).

| Design (6.1–6.4) | Prototype | Why |
| :--- | :--- | :--- |
| `camel-azure-eventhubs` consumer with an `aggregate()` step | `IngestionListener`: an Azure SDK `EventProcessorClient` batch callback that hands one partition's batch to `direct:ingestBatch` | Route 1 stays synchronous with no in-memory aggregation, so a failure reaches the caller and the batch is redelivered. This settles the manual-checkpoint **[VERIFY]** in 6.2 with a custom listener. |
| Checkpoint after upload | `updateCheckpoint()` only after the landing files are stored; checkpoints in a blob container (Azurite locally) | Same guarantee: at-least-once, duplicates removed by Route 2. |
| `landing/eventDate=…/partition=NN/` | `landing/domain=…/eventDate=…/partition=NN/part-<firstSeq>-<lastSeq>.parquet` | The file name comes from the batch's sequence range, so redelivering the same batch overwrites. |
| `camel-parquet-avro` data format | `parquet-avro` generic records | The schema is built at runtime from the column catalogue. |
| Hourly Quartz compaction after a grace period | Camel timer (60 s in end-to-end mode); every domain and day with landing files is merged with its existing day file | Late events need no grace period. The run lock is in-process; several instances need a distributed lock. |
| Rename through a small SDK bean **[VERIFY]** | `AdlsLakeStore.writeAtomic`: upload to a dot-prefixed temporary path, then rename | Confirmed against the real account (hierarchical namespace). |
| Metadata resource server | YAML read from `metadata/` in the app | Stub; the HTTP client is not built. |

Two things the prototype adds to the lake layout: an event that cannot be parsed is written to `quarantine/partition=NN/seq-….jsonl` instead of stopping the batch, and an event whose definition is unknown is kept under `domain=_unknown` with a `qualityFlag`.

A second listener on the `operational-log` consumer group (`OperationalLogWriter`) writes every event to Cosmos DB. In production the workflow engine already does this; the prototype needs it so the timeline drawer has something to read.

---

## 7. Power BI Semantic Model (Phase 1 PoC)

*   **Connection:** native **Azure Data Lake Storage Gen2** connector to `…/reporting/` and `…/reference/`.
*   **Storage mode:** **Import** (Power BI Pro: 1 GB per model, 8 scheduled refreshes/day). Model size is to be measured in the prototype.
*   **Network path:** how the Power BI Service reaches the storage account (firewall rules, gateway) is defined in our Terraform. **[VERIFIED]** With public network access enabled, the Service reaches the account directly; no gateway is needed.
*   **Authentication:** shared key is disabled on the storage account, so the connector uses Entra ID only (**Organizational account** in Desktop, **OAuth2** in the Service). Each folder (`/poc/reporting/`, `/poc/reference/`) is a separate data source and needs its own credential. **[VERIFIED]**
*   **End-to-end data:** the prototype pipeline writes under `/poc/e2e/` (normal run) or `/poc/sim/` (simulation scenario, section 10.6). The model in [`powerbi/`](../powerbi/) reads one of them at a time and currently points at `/poc/sim/reporting/` and `/poc/sim/reference/`; to switch, change the folder in the six storage addresses (`expressions.tmdl` and five files in `tables/`) with Desktop closed. The verified sample under `/poc/reporting/` and `/poc/reference/` is untouched. Each folder is a new pair of data sources that needs its own credentials. Desktop refreshed the `e2e` folders; refresh in the Service is **not yet tested** for `e2e` or `sim`, and no refresh against `sim` is recorded in this document.
*   **Source control:** the report and model are saved as a Power BI project (`powerbi/workflow-analytics-poc.pbip`: TMDL model, PBIR report), so both are reviewable text. The report pages are generated by `powerbi/tools/generate-pages.js`.
*   **Power Query hygiene:**
    *   Decode `%3D` in `[Folder Path]`, then parse `domain` and `eventDate` (`yyyy-MM-dd`) from it.
    *   Filter to the last 90 days on the `eventDate` folder path before expanding files. The prototype model currently uses 400 days (the `Recent` step in `Transitions.tmdl`); 90 days remains the design target.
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

`Workflow` relates one-to-many to `Transitions`. A workflow whose current state is not terminal is **in progress**. In the prototype model `Workflow` also carries the domain attributes (`product`, `loanPurpose`, `amount`, `kycLevel`, `branch`), a transition count, `cycleTimeHours`, and `status` (`Completed` or `In progress`), which comes from a merge with `State` so that "terminal" is read from the workflow's own definition version.

**[VERIFIED]** On the sample (1,292 transitions, 500 workflows) every table loads, `Transitions` and `Workflow` have the expected row counts, and the measures `Workflows`, `Workflows In Progress`, `Failed Workflows`, `Failure Rate`, `Avg Time In State (min)` and `SLA Breaches` match values computed independently from the files.

On the end-to-end data the model loaded 622 workflows and 1,571 transitions at the time of the refresh (the publisher keeps adding more). The measures added for the report pages (`Completed Workflows`, `Successful Workflows`, `Success Rate`, `Failure Rate %`, `Avg Cycle Time (h)`, `Unresolved Outcomes`, `Transition Count`, `Invalid Transitions`, `SLA Breach Rate`, `Avg Time In State (h)`) are built and listed in [`powerbi/README.md`](../powerbi/README.md). They were checked by eye in Desktop, **not** against independently computed values.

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

### 7.3 Report pages

| Page | Answers |
| :--- | :--- |
| Overview | How many workflows, by type and day; in progress, completed, failure rate, SLA breaches, cycle time |
| Outcomes | How many workflows with attribute *x* ended in outcome *y*: channel, product, KYC level |
| Time in state | Where workflows wait; SLA breaches by state; invalid transitions and unresolved outcomes |
| Workflows | One row per `controlRecordId`. Selecting a row raises `dataSelected`, and Angular opens the live timeline |
| Workflow detail | The filtered workflow's transitions from the lake. Angular's "Show in report" filters the report and opens this page |
| Channel outcome table | The original verification table |

A card on Workflow detail shows `(Blank)` instead of 0 when the selected workflow has no rows for that measure (for example no SLA breaches). `Transition Count` must stay without `+ 0`: with it, the detail table lists every workflow's transitions under a `controlRecordId` filter.

---

## 8. Angular UI Container Specification

### 8.1 Packages & Authentication (PoC)
*   **Packages:** `powerbi-client-angular`, `powerbi-client`, `@azure/msal-browser` (`@azure/msal-angular` optional, for a route guard and HTTP interceptor).
*   **Auth model (PoC):** **Embed for your organization (User Owns Data)**. Users sign in via Entra ID (MSAL); Angular acquires a token with scope `https://analysis.windows.net/powerbi/api/Report.Read.All`. Viewers need Power BI Pro licences.

### 8.2 Component Architecture
Target structure for the product. The prototype keeps the same parts as flat files in `powerbi-embed/src/app/`, and adds three pages for running the PoC that are not part of the product design (section 8.5).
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
*   **Wiring:** `loaded`, `rendered`, `error`, `pageChanged` and `dataSelected` are logged in a collapsible event log. A toolbar holds the workflow-type selector (the 8.4 filter) and one button per report page.
*   **Drill-down (8.3):** selecting a row on the **Workflows** page raises `dataSelected`; `report-selection.ts` reads `controlRecordId` from it, and `workflow-timeline.service.ts` calls `GET /api/workflows/{controlRecordId}/timeline` on the pipeline app (port 8085). The drawer shows current state, outcome and category, the declared variables, and each transition with time in state and SLA. The API reads one Cosmos partition and does not return the payload.
*   **Drill back (8.4):** "Show in report" in the drawer applies a `BasicFilter` on `Workflow[controlRecordId]` and opens the **Workflow detail** page. Closing the drawer removes the filter.
*   **Stub report:** `http://localhost:4200/?stub=1` replaces the embedded report with a list of workflows recently seen on the stream and raises the same `dataSelected` payload, so the drawer can be shown without Power BI or a sign-in.
*   **Landing page and sign-out:** signed out, `http://localhost:4200` shows **Sign in with Microsoft**, a link to the stub report and a check that the pipeline API answers. **Sign out** forgets the account in this app only.
*   **PoC pages (no sign-in, not part of the product design):** tabs beside the report, also reachable by address. They read the pipeline app's API, so they need no storage or Cosmos credentials of their own.

    | Page | Address | Shows | API |
    | :--- | :--- | :--- | :--- |
    | Pipeline monitor | `/?view=monitor` | State, run counts, timings and last activity of the three routes, and the ingestion checkpoint per partition; refreshed every 5 seconds | `GET /api/monitor/routes` |
    | Lake | `/?view=lake` | The lake areas in the order the pipeline fills them, their folders, and one file's columns and first 50 rows | `GET /api/lake/files`, `GET /api/lake/file` |
    | Metrics | `/?view=metrics` | Events in the hub, the lake and Cosmos DB; lake size by area and domain; events per hour and per day; a projection from the last hour's rate | `GET /api/monitor/metrics` |

*   **Theme:** the app applies its own dark theme to the embedded report (`report-theme.ts`); the published report keeps its light theme.
*   **Who signs in:** the Power BI user who can see the report, not an Azure admin. Storage permissions are irrelevant to the viewer, because the semantic model reads the lake with its own stored credentials.
*   **Status — [VERIFIED] 2026-12-05.** After sign-in the report renders with its six pages. Selecting `CR-633204` on Workflows opened the drawer with that workflow's two events from Cosmos, and "Show in report" opened Workflow detail listing the same two transitions from the lake. Unit tests cover the selection parsing (5 pass). The API has no authentication and allows any `http://localhost` origin, and the Lake endpoints return the contents of any file in the lake, so it is for local use only.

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

The pipeline is built for real and now runs end to end on a developer machine (section 10.5). v2 replaced Power BI with a stand-in because no tenant was available; a tenant is now available, and the Power BI read path has been tested against it (section 10.3). The stand-ins in 10.2 remain useful for automated tests.

### 10.1 Built for real
*   All three Camel routes in one Spring Boot app.
*   A real ADLS Gen2 account (`parquet`, filesystem `poc`, folder `e2e/`), written with Entra ID only.
*   Event Hubs emulator with 16 partitions, keyed by `controlRecordId`, with consumer groups `analytics` and `operational-log`.
*   A publisher (`WorkflowPublisher`) that walks the definitions and publishes one event per transition: a 14-day backfill of 600 workflows, then about six new workflows a minute, each event sent when its own timestamp arrives. It injects about 2% duplicates. In simulation mode (`publisher.simulation.*`, section 10.6) it instead plays a past period at many times real speed and then stops.
*   The timeline API (`TimelineController`) over Cosmos DB, and the monitor, lake and metrics APIs behind the PoC pages (`MonitorController`, `LakeController`, `MetricsController`).
*   The Power BI project and the Angular container (sections 7 and 8.5).

### 10.2 Stood in
*   **Cosmos DB:** the Linux emulator. The prototype writes the operational log itself (section 6.5).
*   **Metadata resource server:** definition YAML read from a folder in the app, including two versions of one workflow.
*   **Workflow engine:** the publisher.
*   **Power BI model, in automated tests only:** DuckDB over `reporting/` and `reference/`, with the section 7.2 measures written as SQL.
*   **Embedded report, optional:** the Angular stub report (`?stub=1`), for showing the drawer without Power BI.

Not covered: scheduled refresh, licensing, more than one app instance, and Azure-hosted Event Hubs and Cosmos DB.

### 10.3 Confirming Power BI can read the files
1. **Automated:** a conservative Parquet profile (flat schema, UTC millisecond or microsecond timestamps), read back in CI by several independent readers.
2. **Real engine — [VERIFIED] 2026-12-04.** The sample lake (16 day files across two domains, 5 reference files, ZSTD) was loaded from ADLS Gen2 in Power BI Desktop. Every query loaded and every check passed; no change to the Parquet files was needed. Changes to the M scripts: decode `%3D` in folder paths, normalise `eventTimestamp` to UTC, re-assert types after combining, and replace the auto-detected relationships.
3. **Real service — [VERIFIED] 2026-12-04.** Published to My workspace. With OAuth2 credentials on both data sources, an on-demand refresh completed in about 6 seconds without a gateway, and the report showed the same totals. Scheduled refresh was not tested.
4. **Embedding — [VERIFIED] 2026-12-05.** The report renders in the Angular app after sign-in and the drill-down works both ways. See section 8.5.
5. **End-to-end data — Desktop only.** The extended model was refreshed in Desktop from `/poc/e2e/` and published. Refresh in the Service for those folders is not tested (section 7).

### 10.4 Acceptance tests

| Area | Test |
| :--- | :--- |
| Route 1 | Kill an instance mid-batch; after compaction, row count equals events sent. |
| Route 1 | Run two instances and force a rebalance; no loss, duplicates removed. |
| Route 2 | Inject duplicates and late events; 90 files with exact counts; a concurrent reader never sees a partial file. |
| Route 3 | Publish two versions of one workflow; history under the old version keeps its meaning. |
| Model | Both business questions return the counts the producer generated. |
| Schema | Add a catalogue column mid-run; old and new files combine. |

Status: the automated tests cover a storage failure mid-batch with replay, duplicates, late events, older files with missing columns, two definition versions, and the counts against the producer's ground truth through DuckDB. `SyntheticProducerTest` covers the duration limit the simulation relies on. Killing an instance, a forced rebalance across two instances and a concurrent reader have **not** been run. A full 90 days of files was produced by the simulation run (section 10.6), with the lake's row count equal to the events generated; that was a manual run, not an automated test.

### 10.5 Running the end-to-end prototype

Needs Docker, the Azure CLI signed in with `Storage Blob Data Contributor` on the container, and Node for the Angular app. No JDK or Maven is needed on the host.

```powershell
.\scripts\start-e2e.ps1
```

```powershell
cd powerbi-embed; npx ng serve --port 4200
```

| Container | Role |
| :--- | :--- |
| `eventhubs` + `azurite` | Event Hubs emulator and its storage; Azurite also holds the checkpoints |
| `cosmos` | Cosmos DB emulator: database `workflow`, container `controlRecords`, partition key `/controlRecordId` |
| `publisher` | Publishes the synthetic workflows |
| `pipeline` | The three routes, the operational-log writer, and the timeline, monitor, lake and metrics APIs on port 8085 |

*   The Event Hubs emulator starts only with `ACCEPT_EULA=Y` in a git-ignored `.env` file.
*   The container has no signed-in user, so the script writes a short-lived Entra ID token to `.secrets/token` (git-ignored). It lasts about an hour, so the script also opens a minimized window that renews it every 3 minutes (`start-e2e.ps1 -RefreshTokenOnly`). **Limitation:** the pipeline cannot renew the token itself, so lake writes depend on that window staying open and on the `az login` staying valid. Observed on 2026-12-05 with no refresher running: once the token expired every lake call returned `401` (135 ingestion batches, 5 compaction runs and 1 reference run failed in five minutes); checkpoints did not advance, so no events were lost, and after a new token was written the partitions were re-read and caught up in about three minutes without a restart. In Azure this is a managed identity.
*   `.\scripts\start-e2e.ps1 -Lake local` writes the lake to `./lake-e2e` instead of ADLS.
*   Emulator state is lost on `docker compose down`; the lake is kept. Each publisher run uses a new `controlRecordId` range.
*   Power BI does not refresh by itself: open `powerbi/workflow-analytics-poc.pbip`, **Refresh**, **Publish**.

Observed on 2026-12-05 (normal run): about 1,580 events published; landing, reporting and reference files written under `poc/e2e/` (30 day files, 5 reference tables); 622 workflows and 1,571 transitions in the model after a Desktop refresh, with 127 SLA breaches and 6 invalid transitions; the same workflow shown in the Cosmos drawer and on the lake-backed detail page.

### 10.6 Simulation scenario

The normal run takes days to build up history, and none of its workflows lasts longer than about three days. The simulation is a second end-to-end run through the same pipeline that gives the lake three months of history in an hour.

```powershell
docker compose down
.\scripts\start-e2e.ps1 -Scenario simulation
```

*   **Period and speed:** 90 days of workflows, ending now, played back in 60 minutes (2,160 times real speed). `-SimulationDays` and `-SimulationMinutes` change them.
*   **Volume:** about 100 workflows start each weekday and about 25 each weekend day.
*   **Durations:** about half the workflows stall in one state, so durations run from minutes up to 14 days and never longer. Events dated after the end of the period are not published, which leaves the newest workflows in progress.
*   **Timestamps:** events carry their simulated time and are published in that order, so the pipeline fills one day folder after another.
*   **Where it writes:** the lake folder `sim/` (`-Prefix` overrides it), so it does not mix with a normal run under `e2e/`.
*   **Start and end:** `docker compose down` first, so the event hub and Cosmos DB emulators start empty. The publisher container exits when the period has been played; the pipeline keeps running.

Observed on 2026-12-05, against ADLS: 6,959 workflows and 17,209 events generated, 17,578 published with the injected duplicates, in 60 minutes. Afterwards the pipeline was 0 events behind the hub after 3,465 ingestion batches, `landing/` was empty, and `reporting/` held 181 day files (two domains, 2026-09-06 onwards, about 1.55 MB) with 17,209 rows and 6,959 workflows, which equals what was generated. Not recorded: a Power BI refresh against `sim/`, and model size at this volume.

---

## 11. Open Items

*   Confirm the three producer changes (section 3.2).
*   Provide a sample workflow definition YAML to align the parser and field names.
*   Confirm whether definitions already hold outcome categories and SLA thresholds.
*   Name the first three to five attributes to slice by.
*   Decide the catalogue owner and the personal-data flag (section 5.4).
*   ~~Decide where the prototype code lives.~~ This repository (`workflowanalytics`).
*   ~~Confirm the embedded report renders after sign-in, and add a workflow-level table page with `controlRecordId` for drill-through.~~ Done (section 8.5).
*   Set OAuth2 credentials in the Service for the folders the model reads (`/poc/sim/…` now, `/poc/e2e/…` for a normal run), then test refresh there.
*   Refresh the model against `sim/`, record the row counts and the model size, and make the lake folder a model parameter instead of six edited addresses.
*   Move the report from My workspace to a shared workspace, and confirm viewers' Power BI licences (Pro or PPU for user-owns-data).
*   Replace the user OAuth2 refresh credential with a service principal or workspace identity, then test scheduled refresh.
*   Give the pipeline its own identity for the lake (a managed identity in Azure, or a service principal locally) in place of the user token that a host window renews (section 10.5). Out of scope for the PoC.
*   Build the `Date` table. ~~Build the `Unresolved outcomes` and `Invalid transitions` measures.~~ Built.
*   Check the measures added for the report pages against independently computed values (section 7.1).
*   Run the acceptance tests not yet run (section 10.4), and replace the in-process compaction lock before running more than one instance.
*   Replace the token file with a managed identity, and add authentication to the pipeline's API and restrict its allowed origins, before anything leaves a developer machine. The lake endpoints serve any file in the lake.
*   The date filter is relative to today, so a fixed sample stops loading once it is older than the window (400 days in the prototype model, 90 in the design). The publisher avoids this for demos by backfilling relative to now. Set the window back to 90 days before measuring model size.
*   The Metrics page holds every event time in the pipeline's memory to draw its charts, which suits PoC volumes only.

---

## 12. Roadmap

| Phase | Storage & Ingestion | Power BI Mode | Impact |
| :--- | :--- | :--- | :--- |
| **Phase 1: PoC** | Three Camel routes → ADLS Gen2 plain Parquet (`reporting/`, `reference/`) | Import (Pro) | Build Angular container and timeline drawer |
| **Phase 2: Optional** | Same routes and files; add Synapse Serverless SQL views | Import or DirectQuery | Angular unchanged; model re-pointed at views |
| **Phase 3: Fabric** | Convert Parquet folders to Delta; Cosmos DB mirroring to OneLake | Direct Lake | Angular unchanged; **semantic model rebuilt for Direct Lake and reports rebound**; compaction route can be retired |
