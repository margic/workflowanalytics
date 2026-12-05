import { Component, OnInit, computed, signal } from '@angular/core';
import { DatePipe, DecimalPipe } from '@angular/common';
import { Bar, BarChart } from './bar-chart';
import { embedSettings } from './embed.config';

interface Failed {
  error?: string;
}

interface Sized {
  files: number;
  rows: number;
  bytes: number;
}

interface MetricsSnapshot {
  asOf: string;
  uptimeMs: number;
  lake: string;
  pipeline: { ingestedEvents: number; ingestedBatches: number; heapUsedBytes: number; heapMaxBytes: number };
  stream: Failed & {
    available?: boolean;
    partitions?: number;
    events?: number;
    eventsBehind?: number;
    lastEnqueued?: string | null;
  };
  store: Failed & {
    files?: number;
    bytes?: number;
    areas?: { name: string; files: number; bytes: number }[];
    reporting?: {
      rows: number;
      bytes: number;
      workflows: number;
      dayFiles: number;
      newestEvent: string | null;
      eventsLastHour: number;
      days: (Sized & { eventDate: string })[];
      domains: (Sized & { domain: string })[];
      hours: { start: string; events: number }[];
    };
  };
  cosmos: Failed & { available?: boolean; documents?: number; storedSinceStart?: number; bodyBytesSinceStart?: number };
}

const AREAS: Record<string, string> = {
  landing: 'Batches waiting for the next compaction',
  reporting: 'One file per domain and day; what Power BI reads',
  reference: 'Workflow types, states, transitions and outcomes',
  quarantine: 'Events that could not be read',
};

/** Size and rate of the PoC, read from GET /api/monitor/metrics when the page opens and on Refresh. */
@Component({
  selector: 'app-poc-metrics',
  imports: [BarChart, DatePipe, DecimalPipe],
  templateUrl: './poc-metrics.html',
  styleUrl: './poc-metrics.css',
})
export class PocMetrics implements OnInit {
  protected readonly snapshot = signal<MetricsSnapshot | null>(null);
  protected readonly error = signal<string | null>(null);
  protected readonly loading = signal(false);
  protected readonly api = embedSettings.timelineApi;
  protected readonly areaNotes = AREAS;

  protected readonly reporting = computed(() => this.snapshot()?.store.reporting ?? null);

  protected readonly hourBars = computed<Bar[]>(() =>
    (this.reporting()?.hours ?? []).map((h) => {
      const start = new Date(h.start);
      const hour = start.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
      const day = start.toLocaleDateString([], { day: 'numeric', month: 'short' });
      return { label: hour, name: `${day}, ${hour}`, value: h.events };
    }),
  );

  protected readonly dayBars = computed<Bar[]>(() =>
    (this.reporting()?.days ?? []).map((d) => ({
      label: new Date(`${d.eventDate}T00:00:00`).toLocaleDateString([], { day: 'numeric', month: 'short' }),
      name: d.eventDate,
      value: d.rows,
    })),
  );

  /** About eight labels on the day axis however many days there are, so they do not collide. */
  protected readonly dayLabelEvery = computed(() => Math.max(1, Math.ceil(this.dayBars().length / 8)));

  /** Bytes of reporting file per event row. Small day files carry a fixed overhead, so this falls as days fill. */
  protected readonly bytesPerRow = computed(() => {
    const r = this.reporting();
    return r && r.rows ? r.bytes / r.rows : null;
  });

  /** What the last hour's rate adds up to if it holds. */
  protected readonly projection = computed(() => {
    const r = this.reporting();
    const perRow = this.bytesPerRow();
    if (!r || perRow === null) return null;
    const eventsPerDay = r.eventsLastHour * 24;
    return [
      { period: 'Per day', events: eventsPerDay, bytes: eventsPerDay * perRow },
      { period: 'Per 30 days', events: eventsPerDay * 30, bytes: eventsPerDay * 30 * perRow },
      { period: 'Per year', events: eventsPerDay * 365, bytes: eventsPerDay * 365 * perRow },
    ];
  });

  /** Average JSON body of the events stored since the pipeline started, and that times every document. */
  protected readonly cosmosEstimate = computed(() => {
    const c = this.snapshot()?.cosmos;
    if (!c?.storedSinceStart || c.documents == null) return null;
    const average = (c.bodyBytesSinceStart ?? 0) / c.storedSinceStart;
    return { average, total: average * c.documents };
  });

  ngOnInit(): void {
    void this.load();
  }

  protected async load(): Promise<void> {
    this.loading.set(true);
    try {
      const res = await fetch(`${this.api}/api/monitor/metrics`);
      if (!res.ok) {
        throw new Error(`The pipeline answered ${res.status}`);
      }
      this.snapshot.set(await res.json());
      this.error.set(null);
    } catch (e) {
      this.error.set((e as Error).message);
    } finally {
      this.loading.set(false);
    }
  }

  protected size(bytes: number | null | undefined): string {
    if (bytes == null) return '–';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let value = bytes;
    let unit = 0;
    while (value >= 1024 && unit < units.length - 1) {
      value /= 1024;
      unit++;
    }
    return `${unit === 0 || value >= 100 ? value.toFixed(0) : value.toFixed(1)} ${units[unit]}`;
  }

  protected uptime(ms: number): string {
    const minutes = Math.floor(ms / 60000);
    return minutes < 60 ? `${minutes}m` : `${Math.floor(minutes / 60)}h ${minutes % 60}m`;
  }
}
