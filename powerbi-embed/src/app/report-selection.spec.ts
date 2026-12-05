import { controlRecordIdOf, describeSelection, selectionFor } from './report-selection';

describe('report selection', () => {
  it('finds controlRecordId among the identity columns of a table row', () => {
    const selection = {
      dataPoints: [
        {
          identity: [
            { target: { table: 'Workflow', column: 'workflowType' }, equals: 'loan-origination' },
            { target: { table: 'Workflow', column: 'controlRecordId' }, equals: 'CR-090412' },
          ],
          values: [{ target: { table: 'Workflow', measure: 'Workflows' }, value: 1 }],
        },
      ],
    };
    expect(controlRecordIdOf(selection)).toBe('CR-090412');
    expect(describeSelection(selection)).toBe('workflowType=loan-origination, controlRecordId=CR-090412, Workflows=1');
  });

  it('returns null for an aggregated chart and for a cleared selection', () => {
    const bar = { dataPoints: [{ identity: [{ target: { table: 'Workflow', column: 'channel' }, equals: 'BROKER' }] }] };
    expect(controlRecordIdOf(bar)).toBeNull();
    expect(controlRecordIdOf({ dataPoints: [] })).toBeNull();
    expect(controlRecordIdOf(null)).toBeNull();
  });

  it('round-trips the stub selection', () => {
    expect(controlRecordIdOf(selectionFor('CR-1'))).toBe('CR-1');
  });
});
