# Workflow analytics proof of concept

A working example of reporting on workflow events with Apache Camel, Parquet files in Azure Data Lake Storage
Gen2, Power BI and an Angular app that embeds the report.

It answers one question: can workflow state transitions, published as events, become a Power BI report that a
user can drill from into the live history of a single workflow? The answer the prototype gives is yes, on a
developer machine, with the limits listed below.

This is a learning and feasibility project. It is not production software.

![The embedded report with the live timeline drawer open](docs/screenshots/drill-down-timeline.jpg)

## How it works

```text
publisher ──► Event Hubs ──► pipeline (group: analytics)       ──► Parquet files in the lake ──► Power BI
                        └──► pipeline (group: operational-log) ──► Cosmos DB
Angular app ──► embedded Power BI report
            └─► pipeline timeline API ──► Cosmos DB (one workflow at a time)
```

1. A publisher plays the part of a workflow engine. It publishes one event per state transition to an event
   hub, keyed by the workflow's `controlRecordId`.
2. A Spring Boot and Apache Camel pipeline reads the hub and runs three routes:
   - **Ingestion** writes each batch of events as Parquet files under `landing/`.
   - **Compaction** merges them into one deduplicated file per domain, day and partition under `reporting/`.
   - **Reference** turns the workflow definitions (YAML) into lookup tables under `reference/`.
3. A second consumer keeps every event, with its full payload, in Cosmos DB.
4. A Power BI semantic model imports `reporting/` and `reference/` and serves the report.
5. The Angular app embeds the report. Selecting a workflow row opens a drawer with that workflow's live
   timeline, read from Cosmos DB through the pipeline's API.

Only the variables a workflow definition declares for analytics reach the lake and Power BI. The full payload
stays in Cosmos DB.

## The Angular app and what it is for

A Power BI report on its own answers "how many" and "where do workflows wait". It cannot show what is happening
to one workflow right now, because its data is a copy from the last refresh and holds only the columns chosen
for analytics. The Angular app is the container that joins the two views: it hosts the report, listens for what
the user selects in it, and fetches the live detail from the operational store. It also gives the person running
the PoC a place to see that the pipeline is healthy and how much data it has produced.

| View | Address | Purpose |
| :--- | :--- | :--- |
| Report | `http://localhost:4200` after sign-in | The embedded Power BI report, with the app's own page buttons and a workflow-type filter. Selecting a workflow row opens the timeline drawer: current state, outcome, variables and each transition with its time in state and service-level result, read live from Cosmos DB. "Show in report" filters the report to that workflow |
| Stub report | `/?stub=1` | The same drawer and events without Power BI or sign-in, for running the PoC with no tenant |
| Pipeline monitor | `/?view=monitor`, or a tab beside the report | The state of the three Camel routes: runs completed and failed, timings, last activity, and the ingestion checkpoint per partition. Updates every 5 seconds |
| Lake | `/?view=lake`, or a tab beside the report | The files in the lake, laid out the way the pipeline fills them, described below. Updates when opened and on **Refresh** |
| Metrics | `/?view=metrics`, or a tab beside the report | The size and rate of the PoC, described below. Updates when opened and on **Refresh** |

### Lake

![The Lake page](docs/screenshots/lake.png)

The Lake page shows what the pipeline has written and lets you open any file. It reads the lake through the
pipeline's API, so it needs no storage sign-in of its own.

- **Flow:** the top panel draws the three routes and the areas they write: the event hub through Ingestion to
  `landing/` (and `quarantine/` for unreadable events), through Compaction to `reporting/`, and the workflow
  definitions through Reference to `reference/`, with Power BI importing the last two. Each area shows its
  file count, size and when it was last written.
- **Folders:** choosing an area lists its folders in columns, one level per column: domain, day and, under
  `landing/`, hub partition.
- **File:** choosing a file shows its full address, size, row count, each column with its type, and the first
  50 rows.

A `landing/` file disappears once compaction has merged it; the page says so if the file you had open has gone.

### Metrics

![The Metrics page](docs/screenshots/metrics.png)

The Metrics page answers "how big is this getting, and how fast?". Its totals are read from the event hub, the
lake and Cosmos DB themselves, so they do not reset when the pipeline restarts.

| Metric | What it tells you |
| :--- | :--- |
| Events in the hub | Everything published, duplicates included |
| Events in the lake | Rows in the reporting day files, after duplicates are removed |
| Workflows | Distinct control records in the lake |
| Lake size | Bytes and file count, also broken down by area (`landing/`, `reporting/`, `reference/`) and by domain, with bytes per event |
| Cosmos DB documents | One per event, with an estimate of the JSON volume |
| Events in the last hour | The current rate, also shown per minute |
| Events per hour and per day | Two charts, by each event's own time |
| If the last hour's rate holds | Events and reporting-file size per day, per 30 days and per year |
| Pipeline since it started | Events ingested, how far the pipeline is behind the hub, and memory in use |

As an example, about two hours after a fresh start with the default publisher settings the page showed roughly
3,160 events in the hub, 1,320 workflows, a lake of about 350 KB and close to 800 events an hour. The projected
sizes are an upper estimate: small day files carry a fixed overhead per file, so bytes per event fall as
volume grows.

## What is in the repository

| Folder | Contents |
| :--- | :--- |
| [`prototype/workflow-analytics-prototype/`](prototype/workflow-analytics-prototype/) | The pipeline and the publisher: Spring Boot, Apache Camel, Java 21. Has its own README |
| [`powerbi/`](powerbi/) | The report and semantic model as a Power BI project (`.pbip`, text files) |
| [`powerbi-embed/`](powerbi-embed/) | The Angular app: embedded report, timeline drawer, pipeline monitor, lake browser, metrics |
| [`scripts/`](scripts/) | The PowerShell script that starts the stack and keeps the storage token fresh |
| [`docker-compose.yml`](docker-compose.yml), [`docker/`](docker/) | The local stack: emulators, pipeline and publisher |
| [`docs/`](docs/) | The [design specification](docs/poc-design-specification.md), screenshots and a short walkthrough page |
| [`lake/`](lake/) | A small sample lake, as written by the pipeline's one-shot demo |
| [`power-query.md`](power-query.md), [`power-bi-result.md`](power-bi-result.md) | The original Power Query scripts and the record of the first Power BI verification |

## Run it without an Azure account

This path needs only Docker Desktop and Node.js. Nothing leaves your machine, and there is no Power BI.

1. Create a file named `.env` beside `docker-compose.yml` containing `ACCEPT_EULA=Y`. The Event Hubs emulator
   will not start without it; read Microsoft's emulator licence first.
2. Start the stack with the lake in a local folder:

   ```powershell
   .\scripts\start-e2e.ps1 -Lake local
   ```

3. Start the Angular app:

   ```bash
   cd powerbi-embed
   npm ci
   npx ng serve --port 4200
   ```

4. Open `http://localhost:4200/?stub=1`. A stub report lists the workflows on the stream; select one to open
   its live timeline. `http://localhost:4200/?view=monitor` shows the Camel routes and
   `http://localhost:4200/?view=lake` shows the files and `http://localhost:4200/?view=metrics` shows the
   size and rate of the data.

The Parquet files appear under `./lake-e2e`.

## Run it with your own Azure account

The repository holds the author's own account names and IDs. They are identifiers, not secrets, but they will
not work for you. Replace them as follows.

### 1. Storage account

Create a storage account with **hierarchical namespace enabled** (ADLS Gen2) and a container (filesystem). The
prototype's account has shared-key access disabled, so everything authenticates with Entra ID.

| Who | Role, on the container |
| :--- | :--- |
| The user who runs the pipeline (`az login`) | `Storage Blob Data Contributor` |
| The user who refreshes the Power BI model | `Storage Blob Data Reader` |

`Owner` or `Storage Account Contributor` do not grant access to the files.

Then point the pipeline at it:

| Setting | Where | Default |
| :--- | :--- | :--- |
| Account endpoint | `adls.endpoint` in [`application.properties`](prototype/workflow-analytics-prototype/src/main/resources/application.properties) | `https://parquet.dfs.core.windows.net/` |
| Container | `ADLS_FILESYSTEM` in your `.env` file | `poc` |
| Folder inside the container | `-Prefix` on `start-e2e.ps1` | `e2e` |

Start the stack with `az login` done first:

```powershell
.\scripts\start-e2e.ps1
```

The pipeline container has no signed-in user, so the script hands it a short-lived token in `.secrets/token`
(git-ignored). A token lasts about an hour, so the script also opens a minimized PowerShell window that renews
it every 3 minutes. Close that window when you stop the stack. If it is closed while the stack is still up,
lake writes start failing with `401` within the hour; start it again with:

```powershell
.\scripts\start-e2e.ps1 -RefreshTokenOnly
```

### 2. Power BI report

You need Power BI Desktop and a Power BI Pro (or Premium Per User) licence.

1. The storage URL appears in six files under
   [`powerbi/workflow-analytics-poc.SemanticModel/definition/`](powerbi/workflow-analytics-poc.SemanticModel/definition/):
   `expressions.tmdl` and five files in `tables/`. Replace
   `https://parquet.dfs.core.windows.net/poc/sim/` with your account, container and folder in each. The
   model currently points at `sim`, the folder of the simulation scenario below; a normal run writes to
   `e2e`, so use that folder name to report on a normal run.
2. Open `powerbi/workflow-analytics-poc.pbip` in Power BI Desktop.
3. When asked for credentials, choose **Organizational account** and sign in as the user with
   `Storage Blob Data Reader`. Set the privacy level to **Organizational**.
4. Choose **Refresh**, then **Publish**.
5. Open the published report in the Power BI Service and copy the report ID from its address
   (`.../reports/<report id>/...`).

### 3. App registration and the Angular app

Register an application in Microsoft Entra ID:

- **Platform:** single-page application, with redirect URI `http://localhost:4200`.
- **Accounts:** this organizational directory only.
- **API permission:** Power BI Service, delegated, `Report.Read.All`.
- No client secret is needed.

Then edit [`powerbi-embed/src/app/embed.config.ts`](powerbi-embed/src/app/embed.config.ts):

| Setting | Value |
| :--- | :--- |
| `tenantId` | Your Entra tenant ID |
| `clientId` | The application (client) ID of the registration |
| `reportId` | The report ID from step 2 |
| `workspaceId` | `null` for My workspace, or the workspace ID if you published to a shared one |

Start the Angular app as above, open `http://localhost:4200` and choose **Sign in with Microsoft**.

### 4. Seeing new data

The model is in Import mode and does not refresh by itself. To see new events in the report, open the `.pbip`
in Power BI Desktop, choose **Refresh**, then **Publish**. The timeline drawer is always live, because it reads
Cosmos DB and not Power BI.

## Simulating three months in an hour

The normal run publishes a 14-day backfill and then new workflows in real time, so it takes days to build up
history, and no workflow lasts longer than about three days. The simulation scenario is a second end-to-end
run for seeing the pipeline and the report with a longer history:

```powershell
docker compose down
.\scripts\start-e2e.ps1 -Scenario simulation
```

- **Period:** 90 days of workflows, ending now, played back in 60 minutes (2,160 times real speed). Change
  them with `-SimulationDays` and `-SimulationMinutes`.
- **Volume:** about 100 workflows start each weekday and about 25 each weekend day, roughly 7,000 workflows and
  17,000 events in all.
- **Durations:** about half the workflows stall in one state, so durations vary from minutes up to 14 days and
  none runs longer. Workflows that started in the last days of the period are left in progress.
- **Timestamps:** events carry their simulated time and are published in that order, so the pipeline writes
  one day folder after another, about one simulated day every 40 seconds.
- **Where it writes:** the lake folder `sim/` instead of `e2e/`, so it does not mix with a normal run. The
  Lake and Metrics pages follow the pipeline and show it at once. The Power BI model currently reads `sim/`;
  to report on a normal run instead, change `sim` to `e2e` in the six storage addresses (see "Power BI
  report" above).
- **When it ends:** the publisher container exits; the pipeline keeps running so the pages keep working.

`docker compose down` first empties the event hub and Cosmos DB emulators, so the simulation starts clean.

## Customizing the workflows

The workflow definitions and the list of reportable columns are YAML files in
[`prototype/workflow-analytics-prototype/metadata/`](prototype/workflow-analytics-prototype/metadata/). A
definition lists its states (with an optional service-level threshold each) and transitions, and has an
`analytics` block that names the outcome variable and the variables to report on. Sections 4 and 5 of the
[design specification](docs/poc-design-specification.md) describe the contract.

The publisher walks whatever definitions are there and fills unfamiliar variables with random values, so a new
definition produces events without code changes. A new column reaches the Parquet files once it is in
`catalogue.yaml`; the Power BI model shows it only after you add it there too.

## Limitations

**What stands in for the real thing**

- Event Hubs and Cosmos DB are local emulators. Their contents are lost on `docker compose down`.
- The workflow engine is a publisher that generates synthetic events. No real workflow system is connected.
- Workflow definitions come from a folder inside the pipeline, not from a metadata service.

**Power BI**

- The report is refreshed by hand from Power BI Desktop. Refresh in the Power BI Service was verified for an
  earlier sample but not for the end-to-end data, and scheduled refresh was never tested.
- The report sits in one user's My workspace and uses "embed for your organization", so every viewer needs
  their own Power BI licence and access to the report.
- The first measures were checked against independently computed values. The measures added later were
  checked by eye only.

**Security and operations**

- The pipeline's API has no authentication and accepts requests from any `localhost` origin. Through the Lake
  page's endpoints it serves the contents of any file in the lake. Do not expose it beyond your machine.
- Lake access uses a personal sign-in token that expires in about an hour. The pipeline cannot renew it; a
  PowerShell window on the host does, so lake writes depend on that window staying open, the machine staying
  awake and your `az login` staying valid. If the token lapses, every lake write fails with `401` until a
  new one is written. No events are lost: they wait in the event hub and are stored once writes resume, and
  Cosmos DB is unaffected. A real deployment would use a managed identity, or a service principal.
- The compaction lock is in-process, so only one pipeline instance may run.
- Volumes are tiny: a few thousand events in a normal run and about 17,000 in the simulation. Nothing here
  has been load-tested or costed.
- The Metrics page holds every event time in the pipeline's memory to draw its charts, which suits these
  volumes only.

Section 11 of the design specification lists the open items.

## Further reading

- [Design specification](docs/poc-design-specification.md): the architecture, the event and Parquet schemas,
  the definition contract, and what was verified.
- [Pipeline README](prototype/workflow-analytics-prototype/README.md): routes, tests and design notes.
- [Power BI project README](powerbi/README.md): pages, data source and measures.
- [Angular app README](powerbi-embed/README.md): addresses, files and tests.

## Licence

Copyright (c) 2026 Margic LLC. The code and documentation are released under the [MIT License](LICENSE). You may use, copy, change and
share them, including for teaching and commercial work, provided the copyright notice stays with them. They
come with no warranty.

The licence covers this repository only. The Event Hubs and Cosmos DB emulators, Power BI and the Azure
services have their own terms.
