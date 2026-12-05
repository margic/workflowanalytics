import { Component, computed, input, signal } from '@angular/core';
import { DecimalPipe } from '@angular/common';

export interface Bar {
  /** Shown under the axis when the bar is one of the labelled ones, and in the tooltip. */
  label: string;
  /** Longer name for the tooltip and the table, where it differs from the axis label. */
  name?: string;
  value: number;
}

/** A single-series column chart: one bar per entry, a hover and keyboard tooltip, and the same figures as a table. */
@Component({
  selector: 'app-bar-chart',
  imports: [DecimalPipe],
  template: `
    <div class="plot" role="img" [attr.aria-label]="caption()">
      <div class="grid" aria-hidden="true">
        @for (tick of ticks(); track tick) {
          <span [style.bottom.%]="(tick / top()) * 100">{{ tick | number }}</span>
        }
      </div>
      <div class="bars" (mouseleave)="active.set(null)">
        @for (bar of bars(); track $index) {
          <div
            class="slot"
            tabindex="0"
            [attr.aria-label]="(bar.name ?? bar.label) + ': ' + bar.value + ' ' + unit()"
            (mouseenter)="active.set($index)"
            (focus)="active.set($index)"
            (blur)="active.set(null)"
          >
            <div class="bar" [class.on]="active() === $index" [style.height.%]="(bar.value / top()) * 100"></div>
          </div>
        }
        @if (activeBar(); as a) {
          <div class="tip" [style.left.%]="a.left" [class.flip]="a.left > 70">
            <b>{{ a.bar.value | number }}</b> {{ unit() }}<br />{{ a.bar.name ?? a.bar.label }}
          </div>
        }
      </div>
    </div>
    <div class="axis" aria-hidden="true">
      @for (bar of bars(); track $index) {
        <span>{{ $index % labelEvery() === 0 ? bar.label : '' }}</span>
      }
    </div>
    <details>
      <summary>Show as a table</summary>
      <table>
        <thead><tr><th>{{ category() }}</th><th>{{ unit() }}</th></tr></thead>
        <tbody>
          @for (bar of bars(); track $index) {
            <tr><td>{{ bar.name ?? bar.label }}</td><td>{{ bar.value | number }}</td></tr>
          }
        </tbody>
      </table>
    </details>
  `,
  styles: `
    :host {
      display: block;
    }
    .plot {
      position: relative;
      height: 11rem;
      margin: 0.9rem 0 0 2.6rem;
    }
    .grid span {
      position: absolute;
      left: -2.6rem;
      right: 0;
      border-bottom: 1px solid var(--line);
      font-size: 0.64rem;
      line-height: 1;
      color: var(--muted);
      font-variant-numeric: tabular-nums;
    }
    .bars {
      position: absolute;
      inset: 0;
      display: flex;
    }
    .slot {
      flex: 1;
      display: flex;
      align-items: flex-end;
      justify-content: center;
      padding: 0 1px;
      outline: none;
    }
    .bar {
      width: 100%;
      max-width: 1.5rem;
      min-height: 1px;
      border-radius: 4px 4px 0 0;
      background: var(--sky);
      opacity: 0.85;
    }
    .bar.on,
    .slot:focus-visible .bar {
      opacity: 1;
      box-shadow: 0 0 0 2px var(--text);
    }
    .tip {
      position: absolute;
      top: 0;
      z-index: 1;
      padding: 0.35rem 0.55rem;
      border: 1px solid var(--line-strong);
      border-radius: 6px;
      background: var(--panel-raised);
      color: var(--soft);
      font-size: 0.72rem;
      line-height: 1.4;
      white-space: nowrap;
      pointer-events: none;
    }
    .tip.flip {
      transform: translateX(-100%);
    }
    .tip b {
      color: var(--text);
    }
    .axis {
      display: flex;
      margin-left: 2.6rem;
      padding-top: 0.3rem;
      font-size: 0.64rem;
      color: var(--muted);
    }
    .axis span {
      flex: 1;
      min-width: 0;
      text-align: center;
      white-space: nowrap;
      overflow: visible;
    }
    details {
      margin-top: 0.6rem;
      font-size: 0.72rem;
      color: var(--muted);
    }
    summary {
      cursor: pointer;
    }
    table {
      margin-top: 0.4rem;
      border-collapse: collapse;
    }
    th,
    td {
      padding: 0.2rem 1.2rem 0.2rem 0;
      border-bottom: 1px solid var(--line);
      text-align: left;
      font-variant-numeric: tabular-nums;
    }
    td:last-child,
    th:last-child {
      text-align: right;
      padding-right: 0;
    }
  `,
})
export class BarChart {
  readonly bars = input.required<Bar[]>();
  /** What a value counts, for the tooltip and the table: 'events'. */
  readonly unit = input('events');
  /** What a bar stands for, for the table header: 'Hour'. */
  readonly category = input('');
  readonly caption = input('');
  /** Label every nth bar on the axis, so the labels do not collide. */
  readonly labelEvery = input(1);

  protected readonly active = signal<number | null>(null);

  /** The axis maximum: the largest value rounded up to 1, 2 or 5 times a power of ten. */
  protected readonly top = computed(() => {
    const max = Math.max(1, ...this.bars().map((b) => b.value));
    const power = 10 ** Math.floor(Math.log10(max));
    return [1, 2, 5, 10].map((m) => m * power).find((v) => v >= max) ?? max;
  });

  protected readonly ticks = computed(() => [0, this.top() / 2, this.top()]);

  protected readonly activeBar = computed(() => {
    const i = this.active();
    const bars = this.bars();
    return i === null || !bars[i] ? null : { bar: bars[i], left: ((i + 0.5) / bars.length) * 100 };
  });
}
