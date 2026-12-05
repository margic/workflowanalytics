# Workflow analytics prototype

A standalone Spring Boot + Apache Camel prototype of the three routes in the PoC design:

| Route | Camel endpoint | What it does |
| :--- | :--- | :--- |
| 1. Ingestion | `direct:ingestBatch` | One partition's batch of control record events → landing Parquet files, one per domain and day |
| 2. Compaction | `direct:compact` | Landing files → one deduplicated `day.parquet` per domain and day |
| 3. Reference | `direct:publishReference` | Workflow definition YAML → reference tables |

It needs no Azure services. Storage is a local folder, events are synthetic, and workflow
definitions are read from `metadata/`.

## Run

```bash
mvn test
```

```bash
mvn spring-boot:run
```

`spring-boot:run` generates 500 synthetic workflows, runs all three routes once and leaves the
result in `./lake`:

```text
lake/
  landing/domain=…/eventDate=…/partition=NN/part-<firstSeq>-<lastSeq>.parquet   (empty after compaction)
  reporting/domain=…/eventDate=…/day.parquet
  reference/{workflow_type,state,transition,outcome_value,dimension}.parquet
  quarantine/partition=NN/seq-….jsonl                                          (only if events were unreadable)
```

## What stands in for what

| Real component | In the prototype | Where to swap |
| :--- | :--- | :--- |
| Event Hubs partition listener | `PartitionBatchPump`: hands a batch to Route 1 and checkpoints only on success | Azure SDK batch callback calling `direct:ingestBatch` |
| ADLS Gen2 | `LocalLakeStore` (local folder, temp file + atomic rename) | another `LakeStore` implementation |
| Metadata resource server | `MetadataSource` reading `metadata/catalogue.yaml` and `metadata/definitions/*.yaml` | HTTP client in `MetadataSource` |
| Workflow engine | `SyntheticProducer`, which walks the definitions | — |
| Power BI model | DuckDB queries in `ReportModelStandInTest` | — |

## Design points worth knowing

- Parquet is written with `parquet-avro` generic records, not Camel's Parquet data format, because
  the schema is built at runtime from the column catalogue (built-in columns, then core, then the
  domain's columns).
- Route 1 is synchronous and has no in-memory aggregation. A failure propagates to the caller, which
  does not checkpoint, so the batch is delivered again.
- Landing file names come from the batch's sequence range, so redelivering the same batch overwrites.
  Replays with different batch boundaries create duplicates, which Route 2 removes by `eventId`.
- Route 2 compacts every domain and day that has landing files, merging with the existing day file.
  Late events are therefore handled without a grace period.
- Events whose definition is unknown are kept under `domain=_unknown` with a quality flag.
- The compaction lock is in-process. Several app instances need a distributed lock.

## Tests

| Test class | Covers |
| :--- | :--- |
| `IngestionRouteTest` | Extraction, domain/day split, outcome resolution, quality flags, quarantine, idempotent redelivery |
| `DeliveryGuaranteeTest` | Storage failure mid-batch (Camel `AdviceWith`), checkpoint behaviour, replay |
| `CompactionRouteTest` | Merge, dedup, late events, missing columns in older files, run lock |
| `ReferenceRouteTest` | Tables, definition versions, change detection, rejected definitions |
| `DefinitionLintTest` | The definition and catalogue rules |
| `ReportModelStandInTest` | End to end with DuckDB: counts against the producer's ground truth |

## ADLS Gen2 account for the next step

Not wired in yet. Recorded here so the ADLS `LakeStore` implementation can target it.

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
| Container (filesystem) | Not yet chosen |

What this implies:

- The app authenticates with an Entra ID identity (managed identity, service principal, or a developer
  sign-in) holding `Storage Blob Data Contributor` on the container.
- Power BI must connect with an organizational account or service principal; the account-key option
  in the ADLS connector will not work.
