# Workflow analytics: Angular container

An embedded Power BI report with a drill-down drawer. Selecting a workflow row in the report raises
`dataSelected`; the app reads `controlRecordId` from it and asks the backend for that workflow's live
timeline, which comes from one Cosmos DB partition.

```bash
npm ci
npx ng serve --port 4200
```

| URL | What you get |
| :--- | :--- |
| `http://localhost:4200` | Signed out: a landing page with **Sign in with Microsoft**, a link to the stub report, and a check that the pipeline API answers. Signed in: the real report (the redirect URI is registered for port 4200 only) |
| `http://localhost:4200/?view=monitor` | The Camel route monitor, linked from the landing page: state, run counts, timings and last activity for the three routes, and the ingestion checkpoints, refreshed every 5 seconds from `GET /api/monitor/routes`. No sign-in |
| `http://localhost:4200/?view=lake` | The lake files, also a tab beside the report once signed in: the areas in the order the pipeline fills them, the folders of the chosen area column by column, and one file's columns and first rows. Read from `GET /api/lake/files` and `GET /api/lake/file` when the page opens, on **Refresh** and when a file is chosen. No sign-in |
| `http://localhost:4200/?view=metrics` | The PoC metrics, also a tab beside the report once signed in: events in the hub, the lake and Cosmos DB, lake size by area and domain, events per hour and per day, and what the last hour's rate adds up to. Read from `GET /api/monitor/metrics` when the page opens and on **Refresh**. No sign-in |
| `http://localhost:4200/?stub=1` | A stub report: no sign-in and no Power BI. It lists workflows from the stream and raises the same `dataSelected` payload |

**Sign out** in the header forgets the account in this app only and returns to the landing page; you stay signed in to
Microsoft elsewhere. Sign-in always asks which account to use, so that is how to switch accounts.

Both need the pipeline's timeline API on `http://localhost:8085` (`scripts/start-e2e.ps1` at the repository root).

| File | Role |
| :--- | :--- |
| `src/app/app.ts` | Container: report, toolbar (workflow-type filter, page buttons), drawer, event log |
| `src/app/report-selection.ts` | Reads `controlRecordId` out of a `dataSelected` payload |
| `src/app/timeline-drawer.*` | The drawer: state, outcome, variables, each transition with time in state and SLA |
| `src/app/workflow-timeline.service.ts` | Calls `GET /api/workflows/{controlRecordId}/timeline` |
| `src/app/stub-report.ts` | The stub report |
| `src/app/route-monitor.*` | The Camel route monitor page |
| `src/app/lake-browser.*` | The Lake page |
| `src/app/poc-metrics.*` | The PoC metrics page |
| `src/app/bar-chart.ts` | The column chart the metrics page uses: tooltip on hover and focus, and the same figures as a table |
| `src/styles.css` | Design tokens (colours, fonts) shared with `docs/sizzle-reel.html`; components use these and no raw colours |
| `src/app/report-theme.ts` | The same tokens as a Power BI theme, applied when the report is embedded. The published report keeps its own light theme |
| `src/app/embed.config.ts` | Tenant, client, report id, API address |

"Show in report" in the drawer filters the report to that workflow and opens the **Workflow detail** page.
Closing the drawer removes the filter.

```bash
npx ng test --watch=false
```
