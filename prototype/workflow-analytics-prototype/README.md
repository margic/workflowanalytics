# Workflow analytics prototype

A standalone Spring Boot + Apache Camel prototype of the three routes in the PoC design:

| Route | Camel endpoint | What it does |
| :--- | :--- | :--- |
| 1. Ingestion | `direct:ingestBatch` | One partition's batch of control record events → landing Parquet files, one per domain and day |
| 2. Compaction | `direct:compact` | Landing files → one deduplicated `part-NN.parquet` per domain, day and partition |
| 3. Reference | `direct:publishReference` | Workflow definition YAML → reference tables |

By default it needs no Azure services (for the Docker run with emulators and ADLS, see End-to-end mode). Storage is a local folder, events are synthetic, and workflow
definitions are read from `metadata/`.

## Run

The prototype is built together with the row mapper library in `../json-rowmap`, so build from the parent
folder, `prototype/`:

```bash
mvn test
```

```bash
mvn install -DskipTests
cd workflow-analytics-prototype
mvn spring-boot:run
```

`spring-boot:run` generates 500 synthetic workflows, runs all three routes once and leaves the
result in `./lake`:

```text
lake/
  landing/domain=…/eventDate=…/partition=NN/part-<firstSeq>-<lastSeq>.parquet   (empty after compaction)
  reporting/domain=…/eventDate=…/part-NN.parquet                              (NN = Event Hubs partition)
  reference/{workflow_type,state,transition,outcome_value,dimension}.parquet
  quarantine/partition=NN/seq-….jsonl                                          (only if events were unreadable)
```

## End-to-end mode (Docker)

No JDK or Maven is needed on the host; the image builds the app. From the repository root:

```powershell
.\scripts\start-e2e.ps1
```

```powershell
.\scripts\start-e2e.ps1 -Lake local
```

This starts five containers (see `docker-compose.yml`):

| Container | Role |
| :--- | :--- |
| `eventhubs` + `azurite` | Event Hubs emulator: hub `control-record-events`, 16 partitions, consumer groups `analytics` and `operational-log` |
| `cosmos` | Cosmos DB emulator (Linux, HTTPS): database `workflow`, container `controlRecords`, partition key `/controlRecordId` |
| `publisher` | Profile `publisher`. `WorkflowPublisher` walks the definitions and publishes one event per transition, keyed by `controlRecordId`: a backfill over the past 14 days, then new workflows continuously. Each event is sent when its own timestamp arrives, so recent workflows are in progress and move on while you watch |
| `pipeline` | Profile `e2e`. `IngestionListener` (group `analytics`) feeds Route 1 and checkpoints to Azurite after the landing files are stored; Routes 2 and 3 run on timers; `OperationalLogWriter` (group `operational-log`) keeps every event in Cosmos; `TimelineController` serves the drawer on port 8085 |

With `-Lake adls` (the default) the lake is `AdlsLakeStore`: the account in `adls.endpoint`, filesystem `poc`,
folder `e2e/`. The container has no signed-in user, so the script writes a short-lived Entra ID token to
`.secrets/token` (git-ignored) with your `az login`; a minimized window the script opens renews it every 3 minutes.
If that window is closed, lake writes fail with `401` once the token expires; the events wait in the hub and are
stored when a new token is written (`.\scripts\start-e2e.ps1 -RefreshTokenOnly`).
With `-Lake local` the lake is `./lake-e2e`.

`.\scripts\start-e2e.ps1 -Scenario simulation` runs the publisher in simulation mode instead
(`publisher.simulation.*`): 90 days of workflows, ending now, played back in 60 minutes with their simulated
timestamps, written under the lake folder `sim/`. About half the workflows stall in one state, so durations vary
from minutes up to 14 days (`SyntheticProducer.Options.maxDurationSeconds`). The publisher exits when the period
has been played. Run `docker compose down` first so the emulators start empty.

The Event Hubs emulator starts only with `ACCEPT_EULA=Y` in a `.env` file beside `docker-compose.yml`.

| Endpoint | Returns |
| :--- | :--- |
| `GET http://localhost:8085/api/workflows/{controlRecordId}/timeline` | One workflow's transitions from a single-partition Cosmos query, with time in state and SLA per step. The payload is not returned |
| `GET http://localhost:8085/api/lake/files` | Every file in the lake with its size and when it was last written, for the Angular Lake page |
| `GET http://localhost:8085/api/lake/file?path=…&rows=50` | One file: the columns and first rows of a Parquet file, or the first lines of a text file. The path is lake-relative |
| `GET http://localhost:8085/api/demo/recent-workflows` | Demo aid for the Angular stub report: workflows recently seen on the stream, from memory |

Emulator state does not survive `docker compose down`; the lake does. Each publisher run uses a new
`controlRecordId` range, so runs do not collide in the lake.

## What stands in for what

| Real component | In the prototype | Where to swap |
| :--- | :--- | :--- |
| Event Hubs partition listener | `PartitionBatchPump`: hands a batch to Route 1 and checkpoints only on success | `IngestionListener`, used in end-to-end mode |
| ADLS Gen2 | `LocalLakeStore` (local folder, temp file + atomic rename) | `AdlsLakeStore`, used in end-to-end mode |
| Metadata resource server | `MetadataSource` reading `metadata/catalogue.yaml` and `metadata/definitions/*.yaml` | HTTP client in `MetadataSource` |
| Workflow engine | `SyntheticProducer`, which walks the definitions | — |
| Power BI model | DuckDB queries in `ReportModelStandInTest` | — |

## Design points worth knowing

- An event's values are copied to a row by the row mapper library, [json-rowmap](../json-rowmap/README.md),
  which does not change them. The built-in columns and their sources are in
  `src/main/resources/transition-row.yaml`. `SchemaFactory` adds the catalogue's core and domain columns, and
  `BatchExtractor` gives them the sources each workflow definition's analytics block declares.
- The columns an event does not hold are added in `BatchExtractor`, outside the mapper: the join keys,
  `timeInFromStateMs`, the resolved `outcome` and `qualityFlag`.
- Parquet is written with `parquet-avro` generic records, not Camel's Parquet data format, because
  the schema is built at runtime from that spec.
- Route 1 is synchronous and has no in-memory aggregation. A failure propagates to the caller, which
  does not checkpoint, so the batch is delivered again.
- Landing file names come from the batch's sequence range, so redelivering the same batch overwrites.
  Replays with different batch boundaries create duplicates, which Route 2 removes by `eventId`.
- Route 2 compacts every domain, day and partition that has landing files, merging with that partition's
  existing file. A partition has its own file so that a run rewrites only the partitions that received events.
  This relies on an event always arriving on the same partition, which holds because events are keyed by
  `controlRecordId`.
  Late events are therefore handled without a grace period.
- Events whose definition is unknown are kept under `domain=_unknown` with a quality flag.
- The compaction lock is in-process. Several app instances need a distributed lock.

## Tests

| Test class | Covers |
| :--- | :--- |
| `IngestionRouteTest` | Extraction, domain/day split, outcome resolution, quality flags, quarantine, idempotent redelivery |
| `DeliveryGuaranteeTest` | Storage failure mid-batch (Camel `AdviceWith`), checkpoint behaviour, replay |
| `CompactionRouteTest` | Merge per partition, dedup, late events, missing columns in older files, run lock |
| `ReferenceRouteTest` | Tables, definition versions, change detection, rejected definitions |
| `DefinitionLintTest` | The definition and catalogue rules |
| `ReportModelStandInTest` | End to end with DuckDB: counts against the producer's ground truth |

## ADLS Gen2 account

Used by `AdlsLakeStore` in end-to-end mode (`lake.type=adls`).

| Setting | Value |
| :--- | :--- |
| Account | `parquet` |
| DFS endpoint | `https://parquet.dfs.core.windows.net/` |
| Resource group | `platform` |
| Subscription | `a780e279-1cb6-4ed0-9ef6-49029aa50a42` |
| Region | `westus3` |
| Kind / SKU | StorageV2, Standard_LRS, Hot |
| Hierarchical namespace | Enabled (true ADLS Gen2, atomic rename available) |
| Shared key access | **Disabled**: no account keys or key-based SAS; use Entra ID |
| Network | Public access enabled, default action Allow, no private endpoints |
| Container (filesystem) | `poc`; the end-to-end run writes under `e2e/` |

What this implies:

- The app authenticates with an Entra ID identity (managed identity, service principal, or a developer
  sign-in) holding `Storage Blob Data Contributor` on the container.
- Power BI must connect with an organizational account or service principal; the account-key option
  in the ADLS connector will not work.
