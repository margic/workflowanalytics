# Loading the lake into Power BI Desktop

Status: **verified in Power BI Desktop on 2026-12-04** against the sample lake in `poc` (parquet-mr 1.18.2, ZSTD,
16 day files + 5 reference files). All queries load; Transitions = 1,292 rows, Workflow = 500 rows; all measures
match values computed independently from the files.

Connector behaviour observed (relied on by the scripts below):

- `Parquet.Document` reads ZSTD-compressed files without any change.
- `[Folder Path]` from `AzureStorage.DataLake` is URL-escaped: `.../reporting/domain%3Dlending/eventDate%3D2026-11-28/`.
  The `%3D` replace is required; without it `domain` and `eventDate` cannot be parsed.
- Parquet `TIMESTAMP(millis, isAdjustedToUTC=true)` arrives as `datetimezone` with offset `+00:00`; the query converts
  it to a UTC `datetime`. Parquet `int32` (`definitionVersion`) arrives as `Int32.Type`, `int64` as `Int64.Type`.

For each query: **Home → Transform data → New Source → Blank Query → Advanced Editor**, paste, then rename
the query to the name in the heading. When prompted for credentials choose **Organizational account**, set the
level to `https://parquet.dfs.core.windows.net/` (so `reporting/` and `reference/` share one credential) and sign
in with the user that has `Storage Blob Data Reader` on the `poc` container. Signing in to Power BI Desktop itself
does not set data source credentials; they are separate.

Access: shared key is disabled on the account, so only Entra ID data-plane roles work. `Storage Account Contributor`
or subscription `Owner` do not grant file access. Required: `Storage Blob Data Reader` (Power BI user) and
`Storage Blob Data Contributor` (uploader) on the `poc` container.

Power BI Service: after publishing, go to the semantic model **Settings → Data source credentials**. For each of the
two sources (`/poc/reporting/`, `/poc/reference/`) choose **Edit credentials**, set **OAuth2** and privacy
**Organizational**, then **Sign in** (a popup). No gateway is needed. A manual refresh succeeded on 2026-12-04.

## Transitions

```m
let
    Source = AzureStorage.DataLake("https://parquet.dfs.core.windows.net/poc/reporting/"),
    DayFiles = Table.SelectRows(Source, each [Name] = "day.parquet" or (Text.StartsWith([Name], "part-") and Text.EndsWith([Name], ".parquet"))),
    // The connector may return '=' in folder names escaped as %3D
    WithPath = Table.AddColumn(DayFiles, "path", each Text.Replace([Folder Path], "%3D", "="), type text),
    WithDomain = Table.AddColumn(WithPath, "domain",
        each Text.BetweenDelimiters([path], "domain=", "/"), type text),
    WithDate = Table.AddColumn(WithDomain, "eventDate",
        each Date.FromText(Text.BetweenDelimiters([path], "eventDate=", "/"), [Format = "yyyy-MM-dd", Culture = "en-US"]),
        type date),
    // Filter on the folder-derived date before any file is opened.
    // Note: relative to today, so a fixed sample ages out after 90 days.
    Recent = Table.SelectRows(WithDate,
        each [eventDate] >= Date.AddDays(Date.From(DateTime.LocalNow()), -90)),
    WithRows = Table.AddColumn(Recent, "Rows", each
        let
            d = [domain],
            e = [eventDate],
            t = Parquet.Document([Content]),
            withDomain = Table.AddColumn(t, "domain", each d, type text),
            withDate = Table.AddColumn(withDomain, "eventDate", each e, type date)
        in
            withDate),
    // Combines by column name; a column a domain does not have is filled with null
    Combined = Table.Combine(WithRows[Rows]),
    NoEventId = Table.RemoveColumns(Combined, {"eventId"}),
    // eventTimestamp is Parquet TIMESTAMP(millis, isAdjustedToUTC=true). Normalise to a UTC date/time
    // whichever M type the connector returns, so the model never shifts it to the PC's local zone.
    UtcTimestamp = Table.TransformColumns(NoEventId, {{"eventTimestamp",
        each if _ is datetimezone then DateTimeZone.RemoveZone(DateTimeZone.ToUtc(_)) else _, type datetime}}),
    // Re-assert types: columns present in only one domain can lose their type in Table.Combine
    Typed = Table.TransformColumnTypes(UtcTimestamp, {
        {"controlRecordId", type text}, {"workflowType", type text}, {"definitionVersion", Int64.Type},
        {"eventType", type text}, {"fromState", type text}, {"toState", type text},
        {"fromStateKey", type text}, {"toStateKey", type text}, {"transitionKey", type text},
        {"timeInFromStateMs", Int64.Type}, {"outcome", type text}, {"qualityFlag", type text},
        {"customerNumber", type text}, {"channel", type text},
        {"product", type text}, {"loanPurpose", type text}, {"amount", Int64.Type},
        {"kycLevel", type text}, {"branch", type text},
        {"domain", type text}, {"eventDate", type date}})
in
    Typed
```

## Workflow

```m
let
    Source = Transitions,
    Grouped = Table.Group(Source, {"controlRecordId"}, {
        {"workflowType", each List.First([workflowType]), type text},
        {"definitionVersion", each List.Max([definitionVersion]), Int64.Type},
        {"domain", each List.First([domain]), type text},
        {"started", each List.Min([eventTimestamp]), type datetime},
        {"lastUpdated", each List.Max([eventTimestamp]), type datetime},
        {"currentState", each Table.Last(Table.Sort(_, {"eventTimestamp"}))[toState], type text},
        {"outcome", each List.Max(List.RemoveNulls([outcome])), type text},
        {"customerNumber", each List.Max(List.RemoveNulls([customerNumber])), type text},
        {"channel", each List.Max(List.RemoveNulls([channel])), type text}
    }),
    WithStateKey = Table.AddColumn(Grouped, "currentStateKey",
        each [workflowType] & "|" & Text.From([definitionVersion]) & "|" & [currentState], type text),
    WithOutcomeKey = Table.AddColumn(WithStateKey, "outcomeKey",
        each if [outcome] = null then null
             else [workflowType] & "|" & Text.From([definitionVersion]) & "|" & [outcome], type text),
    // started is already UTC (see Transitions)
    WithStartDate = Table.AddColumn(WithOutcomeKey, "startedDate", each Date.From([started]), type date)
in
    WithStartDate
```

## State, TransitionDefinition, OutcomeValue, WorkflowType

One query each; change the file name and the query name.

```m
let
    Source = AzureStorage.DataLake("https://parquet.dfs.core.windows.net/poc/reference/"),
    File = Table.SelectRows(Source, each [Name] = "state.parquet"){0}[Content],
    Result = Parquet.Document(File)
in
    Result
```

| Query name | File |
| :--- | :--- |
| State | `state.parquet` |
| TransitionDefinition | `transition.parquet` |
| OutcomeValue | `outcome_value.parquet` |
| WorkflowType | `workflow_type.parquet` |

## Relationships (Model view)

On load, Power BI auto-detects relationships on `definitionVersion` alone (every table → `WorkflowType`). These are
wrong and make `Workflow[outcomeKey] → OutcomeValue` inactive. In **Modeling → Manage relationships** delete every
`definitionVersion` relationship, set the ones below to active, and add `Transitions[fromStateKey] → State[stateKey]`
(it is not auto-detected). To stop this happening: **File → Options → Current file → Data Load**, untick
"Autodetect new relationships after data is loaded". `WorkflowType` is left unrelated.

| From (many) | To (one) | Note |
| :--- | :--- | :--- |
| `Transitions[controlRecordId]` | `Workflow[controlRecordId]` | |
| `Transitions[fromStateKey]` | `State[stateKey]` | add manually |
| `Transitions[transitionKey]` | `TransitionDefinition[transitionKey]` | auto-detected; set active |
| `Workflow[outcomeKey]` | `OutcomeValue[outcomeKey]` | auto-detected inactive; set active |

All single direction, many-to-one.

## Measures

```dax
Workflows = COUNTROWS ( Workflow )

Workflows In Progress = CALCULATE ( [Workflows], ISBLANK ( Workflow[outcome] ) )

Failed Workflows = CALCULATE ( [Workflows], OutcomeValue[category] = "FAILURE" )

Failure Rate = DIVIDE ( [Failed Workflows], CALCULATE ( [Workflows], NOT ISBLANK ( Workflow[outcome] ) ) )

Avg Time In State (min) = AVERAGE ( Transitions[timeInFromStateMs] ) / 60000

SLA Breaches =
COUNTROWS (
    FILTER ( Transitions, Transitions[timeInFromStateMs] > RELATED ( State[slaMs] ) )
)
```

Home table for all measures: `Workflow`. Each measure was entered as one line in the formula bar.

## Verification query (DAX query view)

```dax
EVALUATE
ROW (
    "Workflows", [Workflows],
    "InProgress", [Workflows In Progress],
    "Failed", [Failed Workflows],
    "FailureRate", [Failure Rate],
    "AvgMin", [Avg Time In State (min)],
    "SLABreaches", [SLA Breaches],
    "TransitionRows", COUNTROWS ( Transitions ),
    "LoanStartedNov28to30", CALCULATE ( [Workflows], Workflow[workflowType] = "loan-origination", Workflow[startedDate] >= DATE ( 2026, 11, 28 ), Workflow[startedDate] <= DATE ( 2026, 11, 30 ) ),
    "BrokerDeclined", CALCULATE ( [Workflows], Workflow[channel] = "BROKER", Workflow[outcome] = "DECLINED" )
)

EVALUATE
SUMMARIZECOLUMNS ( Workflow[workflowType], Workflow[channel], Workflow[outcome], "Workflows", [Workflows] )
ORDER BY Workflow[workflowType], Workflow[channel], Workflow[outcome]
```

## Results for the sample (2026-12-04)

| Check | Expected (computed from files) | Power BI |
| :--- | ---: | ---: |
| Transitions rows (lending / onboarding) | 1,292 (906 / 386) | 1,292 (906 / 386) |
| Workflow rows | 500 | 500 |
| Workflows In Progress | 58 | 58 |
| Failed Workflows | 148 | 148 |
| Failure Rate | 0.3348 | 0.33 |
| Avg Time In State (min) | 145.32 | 145.32 |
| SLA Breaches | 111 | 111 |
| loan-origination started 28–30 Nov 2026 | 134 | 134 |
| channel BROKER ended DECLINED | 22 | 22 |
| workflowType × channel × outcome groups | 24 | 24 (counts match) |
| First event of `CR-000179` (UTC) | 2026-11-28 00:04:55 | 2026-11-28 00:04:55 |

Column types after load: `eventTimestamp` date/time (UTC), `eventDate` date, `definitionVersion`,
`timeInFromStateMs`, `amount` whole number. Non-null counts: onboarding `product`/`loanPurpose`/`amount` = 0,
`kycLevel`/`branch` = 386; lending `kycLevel`/`branch` = 0, `product` = 906, `loanPurpose`/`amount` = 466;
`customerNumber` and `channel` filled on every row of both domains.
