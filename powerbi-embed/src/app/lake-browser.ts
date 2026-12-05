import { Component, OnInit, computed, signal } from '@angular/core';
import { DatePipe, DecimalPipe, NgTemplateOutlet } from '@angular/common';
import { embedSettings } from './embed.config';

interface LakeFile {
  path: string;
  size: number;
  lastModified: string;
}

interface LakeListing {
  asOf: string;
  lake: string;
  location: string;
  files: LakeFile[];
}

interface FileDetail {
  path: string;
  size: number;
  format: 'parquet' | 'text' | 'other';
  rows?: number;
  columns?: { name: string; type: string; optional: boolean }[];
  preview?: (string | number | boolean | null)[][];
  lines?: string[];
}

interface AreaSummary {
  name: string;
  files: number;
  bytes: number;
  latest: string | null;
}

/** A folder or a file in one column of the browser. */
interface Entry {
  name: string;
  /** 'lending' for the folder 'domain=lending'; the file name for a file. */
  label: string;
  folder: boolean;
  files: number;
  bytes: number;
  latest: string;
  /** Lake path of a file; undefined for a folder. */
  path?: string;
}

interface Column {
  heading: string;
  /** Folder names from the area down to this column, to select an entry in it. */
  parents: string[];
  entries: Entry[];
  selected: string | null;
}

const HEADINGS: Record<string, string> = { domain: 'Domain', eventDate: 'Day', partition: 'Hub partition' };

/**
 * The lake as the pipeline fills it: the areas in the order files move through them, then the folders of
 * the chosen area column by column, down to one file and its first rows.
 */
@Component({
  selector: 'app-lake-browser',
  imports: [DatePipe, DecimalPipe, NgTemplateOutlet],
  templateUrl: './lake-browser.html',
  styleUrl: './lake-browser.css',
})
export class LakeBrowser implements OnInit {
  protected readonly listing = signal<LakeListing | null>(null);
  protected readonly error = signal<string | null>(null);
  protected readonly loading = signal(false);
  protected readonly api = embedSettings.timelineApi;

  protected readonly area = signal('reporting');
  /** Folder names chosen under the area, outermost first. */
  protected readonly folders = signal<string[]>([]);
  protected readonly filePath = signal<string | null>(null);
  protected readonly detail = signal<FileDetail | null>(null);
  protected readonly detailError = signal<string | null>(null);
  /** Set when a refresh finds that the open file has gone, which is what compaction does to landing files. */
  protected readonly gone = signal<string | null>(null);

  private readonly areas = computed(() => {
    const byName = new Map<string, AreaSummary>();
    for (const f of this.listing()?.files ?? []) {
      const name = f.path.split('/')[0];
      const a = byName.get(name) ?? { name, files: 0, bytes: 0, latest: null };
      a.files++;
      a.bytes += f.size;
      if (!a.latest || f.lastModified > a.latest) a.latest = f.lastModified;
      byName.set(name, a);
    }
    return byName;
  });

  protected readonly selectedFile = computed(
    () => (this.listing()?.files ?? []).find((f) => f.path === this.filePath()) ?? null,
  );

  /** One column per folder level of the chosen area, ending with the column that holds files. */
  protected readonly columns = computed<Column[]>(() => {
    const files = (this.listing()?.files ?? []).filter((f) => f.path.startsWith(`${this.area()}/`));
    const chosen = this.folders();
    const columns: Column[] = [];
    for (let depth = 0; depth <= chosen.length; depth++) {
      const parents = chosen.slice(0, depth);
      const prefix = [this.area(), ...parents].join('/') + '/';
      const entries = new Map<string, Entry>();
      for (const f of files) {
        if (!f.path.startsWith(prefix)) continue;
        const rest = f.path.slice(prefix.length).split('/');
        const folder = rest.length > 1;
        const e = entries.get(rest[0]) ?? {
          name: rest[0],
          label: folder && rest[0].includes('=') ? rest[0].slice(rest[0].indexOf('=') + 1) : rest[0],
          folder,
          files: 0,
          bytes: 0,
          latest: f.lastModified,
          path: folder ? undefined : f.path,
        };
        e.files++;
        e.bytes += f.size;
        if (f.lastModified > e.latest) e.latest = f.lastModified;
        entries.set(rest[0], e);
      }
      if (!entries.size) break;
      const list = [...entries.values()].sort((a, b) => a.name.localeCompare(b.name, undefined, { numeric: true }));
      const key = list[0].folder && list[0].name.includes('=') ? list[0].name.split('=')[0] : '';
      if (key === 'eventDate') list.reverse(); // newest day first
      columns.push({
        heading: list[0].folder ? (HEADINGS[key] ?? (key || 'Folder')) : 'Files',
        parents,
        entries: list,
        selected: depth < chosen.length ? chosen[depth] : (this.filePath()?.slice(prefix.length) ?? null),
      });
    }
    return columns;
  });

  ngOnInit(): void {
    void this.load();
  }

  protected summary(name: string): AreaSummary {
    return this.areas().get(name) ?? { name, files: 0, bytes: 0, latest: null };
  }

  protected async load(): Promise<void> {
    this.loading.set(true);
    try {
      const res = await fetch(`${this.api}/api/lake/files`);
      if (!res.ok) {
        throw new Error(`The pipeline answered ${res.status}: ${await this.reason(res)}`);
      }
      const listing: LakeListing = await res.json();
      this.listing.set(listing);
      this.error.set(null);
      const open = this.filePath();
      if (open && !listing.files.some((f) => f.path === open)) {
        this.gone.set(open);
        this.filePath.set(null);
        this.detail.set(null);
      } else if (open) {
        void this.openFile(open); // the file may have been rewritten since it was read
      }
    } catch (e) {
      this.error.set((e as Error).message);
    } finally {
      this.loading.set(false);
    }
  }

  protected selectArea(name: string): void {
    this.area.set(name);
    this.folders.set([]);
    this.closeFile();
  }

  protected select(column: Column, entry: Entry): void {
    this.gone.set(null);
    if (entry.folder) {
      this.folders.set([...column.parents, entry.name]);
      this.closeFile();
    } else if (entry.path) {
      this.folders.set(column.parents);
      void this.openFile(entry.path);
    }
  }

  protected closeFile(): void {
    this.filePath.set(null);
    this.detail.set(null);
    this.detailError.set(null);
    this.gone.set(null);
  }

  private async openFile(path: string): Promise<void> {
    this.filePath.set(path);
    this.detailError.set(null);
    try {
      const res = await fetch(`${this.api}/api/lake/file?path=${encodeURIComponent(path)}`);
      if (!res.ok) {
        throw new Error(await this.reason(res));
      }
      const detail: FileDetail = await res.json();
      // A newer selection may have replaced this one while the request was in flight.
      if (this.filePath() === path) {
        this.detail.set(detail);
      }
    } catch (e) {
      if (this.filePath() === path) {
        this.detail.set(null);
        this.detailError.set((e as Error).message);
      }
    }
  }

  private async reason(res: Response): Promise<string> {
    try {
      const body = await res.json();
      return body.error ?? body.message ?? res.statusText;
    } catch {
      return res.statusText || `status ${res.status}`;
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

  protected ago(iso: string | null): string {
    const asOf = this.listing()?.asOf;
    if (!iso || !asOf) return 'never';
    const seconds = Math.max(0, Math.round((Date.parse(asOf) - Date.parse(iso)) / 1000));
    if (seconds < 60) return `${seconds}s ago`;
    if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
    if (seconds < 86400) return `${Math.floor(seconds / 3600)}h ${Math.floor((seconds % 3600) / 60)}m ago`;
    return `${Math.floor(seconds / 86400)}d ago`;
  }
}
