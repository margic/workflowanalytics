import { Component, OnDestroy, OnInit, computed, signal } from '@angular/core';
import { DatePipe, DecimalPipe } from '@angular/common';
import { embedSettings } from './embed.config';

interface RouteStatus {
  id: string;
  /** '1', '2' or '3': which of the three design routes this Camel route belongs to. */
  group: string;
  name: string;
  description: string;
  from: string;
  state: string;
  statistics: boolean;
  exchangesTotal: number;
  exchangesCompleted: number;
  exchangesFailed: number;
  exchangesInflight: number;
  meanProcessingTimeMs: number;
  maxProcessingTimeMs: number;
  lastProcessingTimeMs: number;
  lastCompleted: string | null;
  lastFailed: string | null;
}

interface MonitorSnapshot {
  asOf: string;
  camelVersion: string;
  uptimeMs: number;
  lake: string;
  routes: RouteStatus[];
  checkpoints: Record<string, number>;
}

interface RouteGroup {
  number: string;
  main: RouteStatus;
  helpers: RouteStatus[];
}

const REFRESH_MS = 5000;

/** Live view of the pipeline's Camel routes, read from GET /api/monitor/routes every few seconds. */
@Component({
  selector: 'app-route-monitor',
  imports: [DatePipe, DecimalPipe],
  templateUrl: './route-monitor.html',
  styleUrl: './route-monitor.css',
})
export class RouteMonitor implements OnInit, OnDestroy {
  protected readonly snapshot = signal<MonitorSnapshot | null>(null);
  protected readonly error = signal<string | null>(null);
  protected readonly api = embedSettings.timelineApi;
  private timer?: ReturnType<typeof setInterval>;

  /** The three design routes, each with the helper Camel routes that serve it. */
  protected readonly groups = computed<RouteGroup[]>(() => {
    const routes = this.snapshot()?.routes ?? [];
    return ['1', '2', '3'].flatMap((number) => {
      const members = routes.filter((r) => r.group === number);
      const main = members.find((r) => !r.id.includes('-')) ?? members[0];
      return main ? [{ number, main, helpers: members.filter((r) => r !== main) }] : [];
    });
  });

  protected readonly other = computed(() => (this.snapshot()?.routes ?? []).filter((r) => !r.group));

  protected readonly partitions = computed(() =>
    Object.entries(this.snapshot()?.checkpoints ?? {})
      .map(([partition, sequence]) => ({ partition, sequence }))
      .sort((a, b) => Number(a.partition) - Number(b.partition)),
  );

  protected readonly totals = computed(() => {
    const routes = this.groups().map((g) => g.main);
    return {
      completed: routes.reduce((n, r) => n + (r.exchangesCompleted ?? 0), 0),
      failed: routes.reduce((n, r) => n + (r.exchangesFailed ?? 0), 0),
      stopped: (this.snapshot()?.routes ?? []).filter((r) => r.state !== 'Started').length,
    };
  });

  ngOnInit(): void {
    void this.load();
    this.timer = setInterval(() => void this.load(), REFRESH_MS);
  }

  ngOnDestroy(): void {
    clearInterval(this.timer);
  }

  protected async load(): Promise<void> {
    try {
      const res = await fetch(`${this.api}/api/monitor/routes`);
      if (!res.ok) {
        throw new Error(`The pipeline answered ${res.status}`);
      }
      this.snapshot.set(await res.json());
      this.error.set(null);
    } catch (e) {
      this.error.set((e as Error).message);
    }
  }

  /** 'ok', 'bad' or 'idle', for the status dot and badge. */
  protected tone(r: RouteStatus): string {
    if (r.state !== 'Started') return 'bad';
    if (r.exchangesFailed > 0 && (!r.lastCompleted || (r.lastFailed ?? '') > r.lastCompleted)) return 'bad';
    return r.exchangesTotal > 0 ? 'ok' : 'idle';
  }

  protected toneLabel(r: RouteStatus): string {
    if (r.state !== 'Started') return r.state;
    const tone = this.tone(r);
    return tone === 'bad' ? 'Last run failed' : tone === 'ok' ? 'Running' : 'Waiting for work';
  }

  /** Camel reports -1 when a route has not processed anything yet. */
  protected ms(value: number): string {
    if (value == null || value < 0) return '–';
    return value >= 1000 ? `${(value / 1000).toFixed(1)} s` : `${value} ms`;
  }

  protected ago(iso: string | null): string {
    const asOf = this.snapshot()?.asOf;
    if (!iso || !asOf) return 'never';
    const seconds = Math.max(0, Math.round((Date.parse(asOf) - Date.parse(iso)) / 1000));
    if (seconds < 60) return `${seconds}s ago`;
    if (seconds < 3600) return `${Math.floor(seconds / 60)}m ${seconds % 60}s ago`;
    return `${Math.floor(seconds / 3600)}h ${Math.floor((seconds % 3600) / 60)}m ago`;
  }

  protected uptime(ms: number): string {
    const minutes = Math.floor(ms / 60000);
    return minutes < 60 ? `${minutes}m ${Math.floor((ms % 60000) / 1000)}s` : `${Math.floor(minutes / 60)}h ${minutes % 60}m`;
  }
}
