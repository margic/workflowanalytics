import { Component, OnInit, inject, signal, viewChild } from '@angular/core';
import { PowerBIEmbedModule } from 'powerbi-client-angular';
import { Embed, IReportEmbedConfiguration, models, Report, service } from 'powerbi-client';
import { embedSettings, useStubReport } from './embed.config';
import { PowerBiAuthService } from './powerbi-auth.service';
import { controlRecordIdOf, describeSelection, ReportSelection } from './report-selection';
import { StubReport } from './stub-report';
import { TimelineDrawer } from './timeline-drawer';
import { WorkflowTimeline } from './workflow-timeline.model';
import { WorkflowTimelineService } from './workflow-timeline.service';

interface LoggedEvent {
  time: string;
  name: string;
  detail: string;
}

/**
 * The container: an embedded report on the left, and a drawer on the right that shows the live
 * timeline of whichever workflow is selected in the report.
 */
@Component({
  selector: 'app-root',
  imports: [PowerBIEmbedModule, StubReport, TimelineDrawer],
  templateUrl: './app.html',
  styleUrl: './app.css',
})
export class App implements OnInit {
  private readonly auth = inject(PowerBiAuthService);
  private readonly timelines = inject(WorkflowTimelineService);

  protected readonly stub = useStubReport();
  protected readonly status = signal(this.stub ? 'Stub report' : 'Signing in…');
  protected readonly user = signal('');
  protected readonly embedConfig = signal<IReportEmbedConfiguration | null>(null);
  protected readonly events = signal<LoggedEvent[]>([]);
  protected readonly pages = signal<{ name: string; displayName: string }[]>([]);
  protected readonly workflowTypes = ['', 'loan-origination', 'account-opening'];

  protected readonly selectedWorkflowId = signal<string | null>(null);
  protected readonly timeline = signal<WorkflowTimeline | null>(null);
  protected readonly timelineError = signal<string | null>(null);

  private readonly stubReport = viewChild(StubReport);
  private report?: Report;
  private workflowType = '';

  /** Report → Angular. Keys are powerbi-client event names. */
  protected readonly eventHandlers = new Map<string, (event?: service.ICustomEvent<any>, embed?: Embed) => void>([
    ['loaded', (_e, embed) => void this.onLoaded(embed as Report)],
    ['rendered', () => this.log('rendered', 'visuals rendered')],
    ['pageChanged', (e) => this.log('pageChanged', e?.detail?.newPage?.displayName ?? '')],
    ['error', (e) => {
      const d = e?.detail;
      this.log('error', JSON.stringify(d));
      this.status.set(`Power BI error: ${d?.message ?? 'see event log'}`);
    }],
    ['dataSelected', (e) => this.onDataSelected(e?.detail)],
  ]);

  async ngOnInit(): Promise<void> {
    if (this.stub) {
      return;
    }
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

  private async onLoaded(report: Report): Promise<void> {
    this.report = report;
    this.log('loaded', 'report loaded');
    this.status.set('Report loaded');
    try {
      const pages = await report.getPages();
      this.pages.set(
        pages
          .filter((p) => p.visibility !== models.SectionVisibility.HiddenInViewMode)
          .map((p) => ({ name: p.name, displayName: p.displayName })),
      );
    } catch (e) {
      this.log('error', `getPages: ${(e as Error).message}`);
    }
  }

  /** Report → Angular: a selection that names a workflow opens its live timeline. */
  protected onDataSelected(detail: ReportSelection | null | undefined): void {
    this.log('dataSelected', describeSelection(detail) || '(selection cleared)');
    const controlRecordId = controlRecordIdOf(detail);
    if (controlRecordId) {
      void this.openTimeline(controlRecordId);
    }
  }

  protected async openTimeline(controlRecordId: string): Promise<void> {
    this.selectedWorkflowId.set(controlRecordId);
    this.timeline.set(null);
    this.timelineError.set(null);
    try {
      const timeline = await this.timelines.timeline(controlRecordId);
      // A newer selection may have replaced this one while the request was in flight.
      if (this.selectedWorkflowId() === controlRecordId) {
        this.timeline.set(timeline);
        this.log('timeline', `${controlRecordId}: ${timeline.events.length} events from Cosmos DB`);
      }
    } catch (e) {
      if (this.selectedWorkflowId() === controlRecordId) {
        this.timelineError.set((e as Error).message);
      }
    }
  }

  protected closeTimeline(): void {
    this.selectedWorkflowId.set(null);
    this.timeline.set(null);
    this.timelineError.set(null);
    void this.applyFilters(null);
  }

  /** Angular → report: narrow the report to one workflow and open the page that lists it. */
  protected async showInReport(controlRecordId: string): Promise<void> {
    if (!this.report) return;
    const page = this.pages().find((p) => p.displayName === embedSettings.workflowPageName);
    if (page) {
      await this.report.setPage(page.name);
    }
    await this.applyFilters(controlRecordId);
    this.log('filter', `controlRecordId = ${controlRecordId}`);
  }

  /** Angular → report: replace the report-level filter on Workflow[workflowType]. */
  protected async filterWorkflowType(value: string): Promise<void> {
    this.workflowType = value;
    this.stubReport()?.filterWorkflowType(value);
    await this.applyFilters(null);
    this.log('filter', value ? `workflowType = ${value}` : 'cleared');
  }

  private async applyFilters(controlRecordId: string | null): Promise<void> {
    if (!this.report) return;
    const basic = (column: string, value: string): models.IBasicFilter => ({
      $schema: 'http://powerbi.com/product/schema#basic',
      target: { table: 'Workflow', column },
      operator: 'In',
      values: [value],
      filterType: models.FilterType.Basic,
      requireSingleSelection: true,
    });
    const filters = [
      ...(this.workflowType ? [basic('workflowType', this.workflowType)] : []),
      ...(controlRecordId ? [basic('controlRecordId', controlRecordId)] : []),
    ];
    if (filters.length) {
      await this.report.updateFilters(models.FiltersOperations.Replace, filters);
    } else {
      await this.report.updateFilters(models.FiltersOperations.RemoveAll);
    }
  }

  protected async goToPage(name: string): Promise<void> {
    await this.report?.setPage(name);
  }

  private log(name: string, detail: string): void {
    const time = new Date().toLocaleTimeString();
    this.events.update((list) => [{ time, name, detail }, ...list].slice(0, 50));
  }
}
