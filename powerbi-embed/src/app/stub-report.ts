import { Component, OnDestroy, OnInit, computed, inject, output, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { ReportSelection, selectionFor } from './report-selection';
import { RecentWorkflow } from './workflow-timeline.model';
import { WorkflowTimelineService } from './workflow-timeline.service';

/**
 * Stands in for the embedded Power BI report when there is no tenant or sign-in to hand.
 * It lists workflows recently seen on the stream and raises the same dataSelected payload a
 * workflow-table visual would, so the drill-down wiring can be exercised without Power BI.
 */
@Component({
  selector: 'app-stub-report',
  imports: [DatePipe],
  template: `
    <p class="banner">Stub report — not Power BI. Rows are the workflows most recently seen on the stream.</p>
    @if (error(); as message) {
      <p class="error" role="alert">{{ message }}</p>
    }
    <table>
      <thead>
        <tr><th>Workflow</th><th>Type</th><th>Current state</th><th>Last event</th><th>Updated (UTC)</th></tr>
      </thead>
      <tbody>
        @for (w of rows(); track w.controlRecordId) {
          <tr
            tabindex="0"
            [class.selected]="w.controlRecordId === selected()"
            (click)="select(w)"
            (keydown.enter)="select(w)"
          >
            <td class="id">{{ w.controlRecordId }}</td>
            <td>{{ w.workflowType }}</td>
            <td>{{ w.currentState }}</td>
            <td>{{ w.lastEvent }}</td>
            <td>{{ w.lastUpdated | date: 'd MMM, HH:mm:ss' : 'UTC' }}</td>
          </tr>
        } @empty {
          <tr><td colspan="5" class="empty">No workflows yet. Is the pipeline running?</td></tr>
        }
      </tbody>
    </table>
  `,
  styles: `
    :host { display: block; box-sizing: border-box; height: 100%; overflow: auto; padding: 0.9rem 1.25rem; font-size: 0.8rem; color: var(--soft); }
    .banner { margin: 0 0 0.7rem; padding: 0.4rem 0.7rem; border: 1px solid rgba(251, 191, 36, 0.3); border-radius: 6px; background: rgba(251, 191, 36, 0.1); color: #fcd34d; }
    .error { color: var(--rose); }
    table { width: 100%; border-collapse: collapse; }
    th { text-align: left; font-size: 0.66rem; font-weight: 700; letter-spacing: 0.08em; text-transform: uppercase; color: var(--muted); padding: 0.35rem 0.5rem; border-bottom: 1px solid var(--line-strong); }
    td { padding: 0.4rem 0.5rem; border-bottom: 1px solid var(--line); }
    tbody tr { cursor: pointer; }
    tbody tr:hover, tbody tr.selected { background: var(--panel-raised); }
    tbody tr.selected { box-shadow: inset 2px 0 0 var(--amber); }
    tbody tr:focus-visible { outline: 2px solid var(--sky); outline-offset: -2px; }
    .id { font-family: var(--mono); font-weight: 700; color: var(--sky); }
    .empty { color: var(--muted); cursor: default; }
  `,
})
export class StubReport implements OnInit, OnDestroy {
  private readonly api = inject(WorkflowTimelineService);

  /** Same payload shape as the powerbi-client dataSelected event detail. */
  readonly dataSelected = output<ReportSelection>();

  protected readonly error = signal<string | null>(null);
  protected readonly selected = signal<string | null>(null);
  private readonly workflows = signal<RecentWorkflow[]>([]);
  private readonly workflowType = signal('');
  private timer?: ReturnType<typeof setInterval>;

  protected readonly rows = computed(() => {
    const type = this.workflowType();
    return this.workflows().filter((w) => !type || w.workflowType === type);
  });

  ngOnInit(): void {
    void this.load();
    this.timer = setInterval(() => void this.load(), 5000);
  }

  ngOnDestroy(): void {
    clearInterval(this.timer);
  }

  /** The stub's version of report.updateFilters on Workflow[workflowType]. */
  filterWorkflowType(value: string): void {
    this.workflowType.set(value);
  }

  protected select(w: RecentWorkflow): void {
    this.selected.set(w.controlRecordId);
    this.dataSelected.emit(selectionFor(w.controlRecordId));
  }

  private async load(): Promise<void> {
    try {
      this.workflows.set(await this.api.recentWorkflows());
      this.error.set(null);
    } catch (e) {
      this.error.set(`Cannot reach the timeline API: ${(e as Error).message}`);
    }
  }
}
