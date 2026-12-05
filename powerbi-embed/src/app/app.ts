import { Component, OnInit, inject, signal } from '@angular/core';
import { PowerBIEmbedModule } from 'powerbi-client-angular';
import { Embed, IReportEmbedConfiguration, models, Report, service } from 'powerbi-client';
import { embedSettings } from './embed.config';
import { PowerBiAuthService } from './powerbi-auth.service';

interface LoggedEvent {
  time: string;
  name: string;
  detail: string;
}

@Component({
  selector: 'app-root',
  imports: [PowerBIEmbedModule],
  templateUrl: './app.html',
  styleUrl: './app.css',
})
export class App implements OnInit {
  private readonly auth = inject(PowerBiAuthService);

  protected readonly status = signal('Signing in…');
  protected readonly user = signal('');
  protected readonly embedConfig = signal<IReportEmbedConfiguration | null>(null);
  protected readonly events = signal<LoggedEvent[]>([]);
  protected readonly selectedWorkflowId = signal<string | null>(null);
  protected readonly workflowTypes = ['', 'loan-origination', 'account-opening'];

  private report?: Report;

  /** Report → Angular. Keys are powerbi-client event names. */
  protected readonly eventHandlers = new Map<string, (event?: service.ICustomEvent<any>, embed?: Embed) => void>([
    ['loaded', (_e, embed) => {
      this.report = embed as Report;
      this.log('loaded', 'report loaded');
      this.status.set('Report loaded');
    }],
    ['rendered', () => this.log('rendered', 'visuals rendered')],
    ['error', (e) => {
      const d = e?.detail;
      this.log('error', JSON.stringify(d));
      this.status.set(`Power BI error: ${d?.message ?? 'see event log'}`);
    }],
    ['dataSelected', (e) => this.onDataSelected(e?.detail)],
  ]);

  async ngOnInit(): Promise<void> {
    try {
      const { token, account } = await this.auth.getToken();
      this.user.set(account.username);
      this.status.set('Looking up the report…');

      // Ask the Power BI REST API for the report's embed URL rather than building it by hand.
      const base = embedSettings.workspaceId
        ? `https://api.powerbi.com/v1.0/myorg/groups/${embedSettings.workspaceId}/reports/${embedSettings.reportId}`
        : `https://api.powerbi.com/v1.0/myorg/reports/${embedSettings.reportId}`;
      const res = await fetch(base, { headers: { Authorization: `Bearer ${token}` } });
      if (!res.ok) {
        throw new Error(`Power BI REST ${res.status}: ${await res.text()}`);
      }
      const report = await res.json();
      this.log('rest', `${report.name} → ${report.embedUrl}`);

      this.status.set('Embedding…');
      this.embedConfig.set({
        type: 'report',
        id: report.id,
        embedUrl: report.embedUrl,
        accessToken: token,
        tokenType: models.TokenType.Aad, // user owns data; models.TokenType.Embed for app owns data
        settings: {
          panes: { filters: { visible: false }, pageNavigation: { visible: true } },
        },
      });
    } catch (e) {
      this.status.set(`Failed: ${(e as Error).message}`);
      this.log('failure', (e as Error).message);
    }
  }

  /** Angular → report: replace the report-level filter on Workflow[workflowType]. */
  protected async filterWorkflowType(value: string): Promise<void> {
    if (!this.report) return;
    const filters: models.IBasicFilter[] = value
      ? [{
          $schema: 'http://powerbi.com/product/schema#basic',
          target: { table: 'Workflow', column: 'workflowType' },
          operator: 'In',
          values: [value],
          filterType: models.FilterType.Basic,
          requireSingleSelection: true,
        }]
      : [];
    if (filters.length) {
      await this.report.updateFilters(models.FiltersOperations.Replace, filters);
    } else {
      await this.report.updateFilters(models.FiltersOperations.RemoveAll);
    }
    this.log('filter', value ? `workflowType = ${value}` : 'cleared');
  }

  private onDataSelected(detail: any): void {
    const points: any[] = detail?.dataPoints ?? [];
    // Each data point carries identity (grouping columns) and values (measures) for the clicked row/bar.
    const summary = points
      .map((p) =>
        [...(p.identity ?? []), ...(p.values ?? [])]
          .map((x: any) => `${x.target?.column ?? x.target?.measure}=${x.equals ?? x.value}`)
          .join(', '),
      )
      .join(' | ');
    this.log('dataSelected', summary || '(selection cleared)');

    // The drill-through hook from the design spec: needs a visual that includes controlRecordId.
    const controlRecordId = points[0]?.identity?.find((id: any) => id.target?.column === 'controlRecordId')?.equals;
    this.selectedWorkflowId.set(controlRecordId ?? null);
  }

  private log(name: string, detail: string): void {
    const time = new Date().toLocaleTimeString();
    this.events.update((list) => [{ time, name, detail }, ...list].slice(0, 50));
  }
}
