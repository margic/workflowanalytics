import { Component, computed, input, output } from '@angular/core';
import { DatePipe } from '@angular/common';
import { WorkflowTimeline } from './workflow-timeline.model';

/** "2h 05m", "3m 12s", "850 ms". */
export function formatDuration(ms: number | undefined): string {
  if (ms == null) return '';
  if (ms < 1000) return `${ms} ms`;
  const s = Math.round(ms / 1000);
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m ${String(s % 60).padStart(2, '0')}s`;
  const h = Math.floor(m / 60);
  if (h < 24) return `${h}h ${String(m % 60).padStart(2, '0')}m`;
  return `${Math.floor(h / 24)}d ${String(h % 24).padStart(2, '0')}h`;
}

/** The drill-down drawer: one workflow's transitions, read live from the operational log. */
@Component({
  selector: 'app-timeline-drawer',
  imports: [DatePipe],
  templateUrl: './timeline-drawer.html',
  styleUrl: './timeline-drawer.css',
})
export class TimelineDrawer {
  readonly controlRecordId = input.required<string>();
  readonly timeline = input<WorkflowTimeline | null>(null);
  readonly error = input<string | null>(null);
  /** False with the stub report, which has no pages to move to. */
  readonly canShowInReport = input(true);

  readonly closed = output<void>();
  readonly refresh = output<void>();
  readonly showInReport = output<string>();

  protected readonly duration = formatDuration;

  protected readonly status = computed(() => {
    const t = this.timeline();
    if (!t) return { label: '', tone: '' };
    if (!t.terminal) return { label: 'In progress', tone: 'run' };
    switch (t.outcomeCategory) {
      case 'SUCCESS':
        return { label: t.outcome ?? 'Success', tone: 'ok' };
      case 'FAILURE':
        return { label: t.outcome ?? 'Failure', tone: 'bad' };
      case 'CANCELLED':
        return { label: t.outcome ?? 'Cancelled', tone: 'muted' };
      default:
        return { label: t.outcome ?? 'No outcome', tone: 'warn' };
    }
  });

  protected readonly variables = computed(() =>
    Object.entries(this.timeline()?.variables ?? {}).filter(([, v]) => v !== null && v !== ''),
  );

  protected readonly breaches = computed(() => (this.timeline()?.events ?? []).filter((e) => e.slaBreached).length);
}
