### Power BI Desktop compatibility check — result (2026-12-04)

**Setup.** The sample pipeline output (16 daily `reporting/domain=…/eventDate=…/day.parquet` files, 1,292 transition rows, 500 workflows, plus 5 `reference/*.parquet` files; all written by parquet-mr 1.18.2 with ZSTD) was uploaded to ADLS Gen2 account `parquet`, container `poc`. Shared key access is disabled, and Power BI Desktop connected with `AzureStorage.DataLake` using an Organizational account (Entra ID) that has `Storage Blob Data Reader` on the container.

**Result: pass.** Power Query reads the files as written. **No change to the Parquet files was needed:** ZSTD stays, and Snappy is not required.

- All six queries load without error: `Transitions`, `Workflow`, `State`, `TransitionDefinition`, `OutcomeValue` and `WorkflowType`.
- `Transitions` has 1,292 rows (906 lending, 386 onboarding), and `Workflow` has 500.
- `domain` and `eventDate` come from the folder path, not from the files.
- `eventTimestamp` (Parquet TIMESTAMP millis, UTC-adjusted) arrives as `datetimezone` +00:00 and is loaded as a UTC date/time.
- `definitionVersion` arrives as Int32, and `timeInFromStateMs` and `amount` as Int64; all load as whole numbers.
- No column types were lost when the two domains were combined. Domain-only columns are null on the other domain's rows: `product`, `loanPurpose` and `amount` for onboarding, and `kycLevel` and `branch` for lending. The core columns `customerNumber` and `channel` are filled on every row.
- A table of `Workflow` by `workflowType`, `channel` and `outcome` answers both questions. Examples: 134 loan-origination workflows started 28–30 Nov, and 22 BROKER workflows ended DECLINED.
- Every measure matches values computed independently from the files: in-progress 58, failed 148, failure rate 0.33, average time in state 145.32 min, and 111 SLA breaches.

**Changes made to the M scripts and model** (`power-query.md` is updated):

1. **Folder path:** `AzureStorage.DataLake` returns `[Folder Path]` URL-escaped (`domain%3Dlending/eventDate%3D2026-11-28/`). The original path parsing would have failed; the script now replaces `%3D` with `=` first.
2. **Timestamps:** `eventTimestamp` is normalised to a UTC `datetime` in M. Otherwise the model converts `datetimezone` to local time. The `Workflow` columns `started` and `lastUpdated` are typed `datetime` to match.
3. **Types:** column types are set explicitly after `Table.Combine` as a safeguard, and `eventDate` is parsed with an explicit `yyyy-MM-dd` format.
4. **Relationships:** Power BI auto-detects wrong relationships on `definitionVersion` alone, and they make `Workflow → OutcomeValue` inactive. They have to be deleted, or autodetect turned off. `Transitions[fromStateKey] → State[stateKey]` must be added by hand. `Transitions[transitionKey] → TransitionDefinition` is kept as a fourth relationship.

**Known limitations:**

- `Transitions` keeps the last 90 days relative to today (folder-date filter), so this fixed sample will stop loading after about late February 2027.
- Access needs a data-plane role. `Storage Account Contributor` or subscription `Owner` is not enough when shared key is disabled.

**Power BI Service refresh: pass.** The .pbix was published to My workspace. In the semantic model settings, both data sources (`parquet.dfs.core.windows.net` paths `/poc/reporting/` and `/poc/reference/`) were set to **OAuth2** with privacy level **Organizational**, signed in as the same Entra user. An on-demand refresh then completed in about 6 seconds without a gateway, and the report showed the same totals (500 workflows, 148 failed).

Notes for operations:
- Each path is its own data source, so the credential prompt appears twice.
- The Service's OAuth sign-in opens a popup that the user has to click through.
- OAuth2 credentials stored this way are user tokens that expire. For a scheduled refresh in production, use a service principal or workspace identity with `Storage Blob Data Reader` instead of a personal account.
