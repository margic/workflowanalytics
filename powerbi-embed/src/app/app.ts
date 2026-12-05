import { Component, OnInit, inject, signal, viewChild } from '@angular/core';
import { PowerBIEmbedModule } from 'powerbi-client-angular';
import { Embed, IReportEmbedConfiguration, models, Report, service } from 'powerbi-client';
import { AccountInfo } from '@azure/msal-browser';
import { embedSettings, standaloneView, useStubReport } from './embed.config';
import { reportTheme } from './report-theme';
import { PowerBiAuthService } from './powerbi-auth.service';
import { controlRecordIdOf, describeSelection, ReportSelection } from './report-selection';
import { LakeBrowser } from './lake-browser';
import { PocMetrics } from './poc-metrics';
import { RouteMonitor } from './route-monitor';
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
 * The container. Signed out, it is a landing page. Signed in (or with ?stub=1), it is an embedded report
 * on the left and a drawer on the right that shows the live timeline of the workflow selected in the report.
 */
@Component({
  selector: 'app-root',
  imports: [LakeBrowser, PocMetrics, PowerBIEmbedModule, RouteMonitor, StubReport, TimelineDrawer],
  templateUrl: './app.html',
  styleUrl: './app.css',
})
export class App implements OnInit {
  private readonly auth = inject(PowerBiAuthService);
  private readonly timelines = inject(WorkflowTimelineService);

  protected readonly stub = useStubReport();
  /** The monitor or the metrics opened by address, without signing in. */
  protected readonly standalone = standaloneView();
  /** 'starting' until we know whether someone is signed in. */
  protected readonly view = signal<'starting' | 'landing' | 'report' | 'monitor' | 'lake' | 'metrics'>(
    this.standalone ?? (this.stub ? 'report' : 'starting'),
  );
  protected readonly status = signal(
    this.standalone === 'monitor'
      ? 'Pipeline monitor'
      : this.standalone === 'lake'
        ? 'Lake'
        : this.standalone === 'metrics'
          ? 'PoC metrics'
          : this.stub
            ? 'Stub report'
            : 'Checking sign-in…',
  );
  protected readonly user = signal('');
  /** Once in the report view, which tab is showing. The report stays loaded behind the others. */
  protected readonly tab = signal<'report' | 'monitor' | 'lake' | 'metrics'>('report');
  /** The event log is closed until asked for. */
  protected readonly logOpen = signal(false);
  protected readonly signInError = signal<string | null>(null);
  /** Whether the pipeline's timeline API answers: null while checking. */
  protected readonly pipelineUp = signal<boolean | null>(null);
  protected readonly timelineApi = embedSettings.timelineApi;
  protected readonly embedConfig = signal<IReportEmbedConfiguration | null>(null);
  protected readonly events = signal<LoggedEvent[]>([]);
  protected readonly pages = signal<{ name: string; displayName: string }[]>([]);
  protected readonly activePage = signal('');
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
    ['pageChanged', (e) => {
      this.activePage.set(e?.detail?.newPage?.name ?? '');
      this.log('pageChanged', e?.detail?.newPage?.displayName ?? '');
    }],
    ['error', (e) => {
      const d = e?.detail;
      this.log('error', JSON.stringify(d));
      this.status.set(`Power BI error: ${d?.message ?? 'see event log'}`);
    }],
    ['dataSelected', (e) => this.onDataSelected(e?.detail)],
  ]);

  async ngOnInit(): Promise<void> {
    if (this.standalone) {
      return;
    }
    void this.checkPipeline();
    if (this.stub) {
      return;
    }
    try {
      const account = await this.auth.restore();
      if (account) {
        await this.loadReport(account);
      } else {
        this.status.set('Signed out');
        this.view.set('landing');
      }
    } catch (e) {
      // For example the user cancelled at Microsoft, or picked an account from another directory.
      this.signInError.set((e as Error).message);
      this.status.set('Signed out');
      this.view.set('landing');
    }
  }

  protected async signIn(): Promise<void> {
    this.signInError.set(null);
    this.status.set('Going to Microsoft sign-in…');
    try {
      await this.auth.signIn();
    } catch (e) {
      this.signInError.set((e as Error).message);
      this.status.set('Signed out');
    }
  }

  /** Forget the account in this app and go back to the landing page, where another account can be chosen. */
  protected async signOut(): Promise<void> {
    await this.auth.signOut();
    this.report = undefined;
    this.embedConfig.set(null);
    this.pages.set([]);
    this.events.set([]);
    this.selectedWorkflowId.set(null);
    this.timeline.set(null);
    this.timelineError.set(null);
    this.user.set('');
    this.tab.set('report');
    this.logOpen.set(false);
    this.status.set('Signed out');
    this.view.set('landing');
  }

  private async checkPipeline(): Promise<void> {
    try {
      const res = await fetch(`${embedSettings.timelineApi}/api/demo/recent-workflows?limit=1`);
      this.pipelineUp.set(res.ok);
    } catch {
      this.pipelineUp.set(false);
    }
  }

  private async loadReport(account: AccountInfo): Promise<void> {
    this.user.set(account.username);
    this.view.set('report');
    try {
      this.status.set('Getting a Power BI token…');
      const token = await this.auth.getToken(account);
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
        // The published report keeps its own light theme; this one applies only inside this app.
        theme: { themeJson: reportTheme },
        settings: {
          background: models.BackgroundType.Transparent,
          // The toolbar's page buttons replace Power BI's own page tabs.
          panes: { filters: { visible: false }, pageNavigation: { visible: false } },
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
      this.activePage.set(pages.find((p) => p.isActive)?.name ?? '');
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
