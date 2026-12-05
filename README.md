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
   - **Compaction** merges them into one deduplicated file per domain and day under `reporting/`.
   - **Reference** turns the workflow definitions (YAML) into lookup tables under `reference/`.
3. A second consumer keeps every event, with its full payload, in Cosmos DB.
4. A Power BI semantic model imports `reporting/` and `reference/` and serves the report.
5. The Angular app embeds the report. Selecting a workflow row opens a drawer with that workflow's live
   timeline, read from Cosmos DB through the pipeline's API.

Only the variables a workflow definition declares for analytics reach the lake and Power BI. The full payload
stays in Cosmos DB.

## What is in the repository

| Folder | Contents |
| :--- | :--- |
| [`prototype/workflow-analytics-prototype/`](prototype/workflow-analytics-prototype/) | The pipeline and the publisher: Spring Boot, Apache Camel, Java 21. Has its own README |
| [`powerbi/`](powerbi/) | The report and semantic model as a Power BI project (`.pbip`, text files) |
| [`powerbi-embed/`](powerbi-embed/) | The Angular app: embedded report, timeline drawer, pipeline monitor |
| [`scripts/`](scripts/) | PowerShell scripts that start the stack and keep the storage token fresh |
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
   its live timeline. `http://localhost:4200/?view=monitor` shows the Camel routes.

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
(git-ignored). It lasts about an hour. For a longer run, keep this going in another terminal:

```powershell
.\scripts\refresh-adls-token.ps1
```

### 2. Power BI report

You need Power BI Desktop and a Power BI Pro (or Premium Per User) licence.

1. The storage URL appears in six files under
   [`powerbi/workflow-analytics-poc.SemanticModel/definition/`](powerbi/workflow-analytics-poc.SemanticModel/definition/):
   `expressions.tmdl` and five files in `tables/`. Replace
   `https://parquet.dfs.core.windows.net/poc/e2e/` with your account, container and folder in each.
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

- The pipeline's API has no authentication and accepts requests from any `localhost` origin. Do not expose it
  beyond your machine.
- Lake access uses a personal sign-in token that expires in about an hour. A real deployment would use a
  managed identity.
- The compaction lock is in-process, so only one pipeline instance may run.
- Volumes are tiny: a few thousand events. Nothing here has been load-tested or costed.

Section 11 of the design specification lists the open items.

## Further reading

- [Design specification](docs/poc-design-specification.md): the architecture, the event and Parquet schemas,
  the definition contract, and what was verified.
- [Pipeline README](prototype/workflow-analytics-prototype/README.md): routes, tests and design notes.
- [Power BI project README](powerbi/README.md): pages, data source and measures.
- [Angular app README](powerbi-embed/README.md): addresses, files and tests.

## Licence

The code and documentation are released under the [MIT License](LICENSE). You may use, copy, change and
share them, including for teaching and commercial work, provided the copyright notice stays with them. They
come with no warranty.

The licence covers this repository only. The Event Hubs and Cosmos DB emulators, Power BI and the Azure
services have their own terms.
