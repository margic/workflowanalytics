/** A selection in a report visual, in the shape powerbi-client puts in the dataSelected event detail. */
export interface ReportSelection {
  dataPoints?: {
    identity?: { target?: { table?: string; column?: string }; equals?: unknown }[];
    values?: { target?: { table?: string; column?: string; measure?: string }; value?: unknown }[];
  }[];
}

/**
 * The workflow a selection points at, or null. Only a visual that has controlRecordId on it can say:
 * an aggregated chart carries the category it was grouped by and nothing else.
 */
export function controlRecordIdOf(selection: ReportSelection | null | undefined): string | null {
  for (const point of selection?.dataPoints ?? []) {
    const identity = point.identity?.find((i) => i.target?.column === 'controlRecordId');
    if (identity?.equals != null) {
      return String(identity.equals);
    }
    const value = point.values?.find((v) => v.target?.column === 'controlRecordId');
    if (value?.value != null) {
      return String(value.value);
    }
  }
  return null;
}

/** One line per selected point, for the event log. */
export function describeSelection(selection: ReportSelection | null | undefined): string {
  return (selection?.dataPoints ?? [])
    .map((p) =>
      [
        ...(p.identity ?? []).map((i) => `${i.target?.column}=${i.equals}`),
        ...(p.values ?? []).map((v) => `${v.target?.column ?? v.target?.measure}=${v.value}`),
      ].join(', '),
    )
    .join(' | ');
}

/** Builds the selection a workflow-table row would raise. Used by the stub report. */
export function selectionFor(controlRecordId: string): ReportSelection {
  return {
    dataPoints: [
      { identity: [{ target: { table: 'Workflow', column: 'controlRecordId' }, equals: controlRecordId }], values: [] },
    ],
  };
}
