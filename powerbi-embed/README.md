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
| `http://localhost:4200` | The real report. Signs in with Entra ID (the redirect URI is registered for port 4200 only) |
| `http://localhost:4200/?stub=1` | A stub report: no sign-in and no Power BI. It lists workflows from the stream and raises the same `dataSelected` payload |

Both need the pipeline's timeline API on `http://localhost:8085` (`scripts/start-e2e.ps1` at the repository root).

| File | Role |
| :--- | :--- |
| `src/app/app.ts` | Container: report, toolbar (workflow-type filter, page buttons), drawer, event log |
| `src/app/report-selection.ts` | Reads `controlRecordId` out of a `dataSelected` payload |
| `src/app/timeline-drawer.*` | The drawer: state, outcome, variables, each transition with time in state and SLA |
| `src/app/workflow-timeline.service.ts` | Calls `GET /api/workflows/{controlRecordId}/timeline` |
| `src/app/stub-report.ts` | The stub report |
| `src/app/embed.config.ts` | Tenant, client, report id, API address |

"Show in report" in the drawer filters the report to that workflow and opens the **Workflow detail** page.
Closing the drawer removes the filter.

```bash
npx ng test --watch=false
```
