// Values for the PoC. App registration "workflow-analytics-poc-spa" (SPA, single tenant, no secret).
export const embedSettings = {
  /** Entra tenant that holds the Power BI user and the storage account. */
  tenantId: 'd84c323c-384e-41a7-94b5-3b4efbdf9ef4',
  /** Application (client) ID of the SPA app registration. */
  clientId: 'cfddbb6b-6c75-4964-b33d-f2d7129cba97',
  /** Must match a "Single-page application" redirect URI on the app registration. */
  redirectUri: 'http://localhost:4200',
  /** Published report "workflow-analytics-poc". */
  reportId: 'bd69076b-bd55-437f-9bc0-e85c6f800d72',
  /** null = "My workspace". Set to the workspace (group) ID once the report moves to a shared workspace. */
  workspaceId: null as string | null,
  /** Delegated Power BI permission requested by the app (embed for your organization / user owns data). */
  scopes: ['https://analysis.windows.net/powerbi/api/Report.Read.All'],
  /** Backend API that reads one workflow's events from Cosmos DB (the pipeline container). */
  timelineApi: 'http://localhost:8085',
  /** The report page that lists one workflow's transitions, opened by "Show in report". */
  workflowPageName: 'Workflow detail',
};

/**
 * Open the app with ?view=monitor for the Camel route monitor, ?view=lake for the lake files or
 * ?view=metrics for the PoC metrics: no sign-in and no Power BI.
 */
export function standaloneView(): 'monitor' | 'lake' | 'metrics' | null {
  const view = new URLSearchParams(globalThis.location?.search ?? '').get('view');
  return view === 'monitor' || view === 'lake' || view === 'metrics' ? view : null;
}

/** Open the app with ?stub=1 to use the stub report: no sign-in and no Power BI, same events and filter calls. */
export function useStubReport(): boolean {
  return new URLSearchParams(globalThis.location?.search ?? '').has('stub');
}
