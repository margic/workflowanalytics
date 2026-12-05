// Generates the report pages of workflow-analytics-poc.Report (PBIR format) from the layout below.
// Run from the powerbi folder:  node tools/generate-pages.js
// Power BI Desktop must not have the project open; reopen the .pbip afterwards.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const root = path.join(__dirname, '..', 'workflow-analytics-poc.Report', 'definition', 'pages');
const VISUAL_SCHEMA = 'https://developer.microsoft.com/json-schemas/fabric/item/report/definition/visualContainer/2.15.0/schema.json';
const PAGE_SCHEMA = 'https://developer.microsoft.com/json-schemas/fabric/item/report/definition/page/2.1.0/schema.json';
const PAGES_SCHEMA = 'https://developer.microsoft.com/json-schemas/fabric/item/report/definition/pagesMetadata/1.1.0/schema.json';

// Stable ids, so regenerating does not churn the files in git.
const id = (text) => crypto.createHash('sha1').update(text).digest('hex').slice(0, 20);
const lit = (value) => ({ expr: { Literal: { Value: value } } });
const ref = (kind, entity, property) => ({
  field: { [kind]: { Expression: { SourceRef: { Entity: entity } }, Property: property } },
  queryRef: `${entity}.${property}`,
  nativeQueryRef: property,
});
const c = (entity, property) => ref('Column', entity, property);
const m = (property) => ref('Measure', 'Workflow', property);

function visual(type, title, [x, y, width, height], roles, objects) {
  const queryState = {};
  for (const [role, fields] of Object.entries(roles)) {
    queryState[role] = { projections: fields };
  }
  return { type, title, position: { x, y, width, height }, queryState, objects };
}
const card = (title, measure, box) => visual('card', title, box, { Values: [m(measure)] });
const slicer = (title, column, box) =>
  visual('slicer', title, box, { Values: [column] }, { data: [{ properties: { mode: lit("'Dropdown'") } }] });

const W = 1280;
const cardsRow = (y, items) => {
  const gap = 16, width = (W - 32 - gap * (items.length - 1)) / items.length;
  return items.map(([title, measure], i) => card(title, measure, [16 + i * (width + gap), y, width, 110]));
};

const pages = [
  {
    displayName: 'Overview',
    visuals: [
      slicer('Workflow type', c('Workflow', 'workflowType'), [16, 12, 300, 64]),
      slicer('Channel', c('Workflow', 'channel'), [332, 12, 300, 64]),
      ...cardsRow(88, [
        ['Workflows started', 'Workflows'], ['In progress', 'Workflows In Progress'],
        ['Completed', 'Completed Workflows'], ['Failure rate', 'Failure Rate %'],
        ['SLA breaches', 'SLA Breaches'], ['Avg cycle time (h)', 'Avg Cycle Time (h)'],
      ]),
      visual('clusteredColumnChart', 'Workflows started per day, by type', [16, 214, 800, 490],
        { Category: [c('Workflow', 'startedDate')], Series: [c('Workflow', 'workflowType')], Y: [m('Workflows')] }),
      visual('donutChart', 'Workflows by outcome', [832, 214, 432, 240],
        { Category: [c('Workflow', 'outcome')], Y: [m('Workflows')] }),
      visual('clusteredBarChart', 'Workflows by current state', [832, 464, 432, 240],
        { Category: [c('Workflow', 'currentState')], Y: [m('Workflows')] }),
    ],
  },
  {
    displayName: 'Outcomes',
    visuals: [
      slicer('Workflow type', c('Workflow', 'workflowType'), [16, 12, 300, 64]),
      slicer('Product', c('Workflow', 'product'), [332, 12, 300, 64]),
      visual('pivotTable', 'Workflows with attribute x that ended in outcome y: channel by outcome', [16, 88, 620, 300],
        { Rows: [c('Workflow', 'channel')], Columns: [c('Workflow', 'outcome')], Values: [m('Workflows')] }),
      visual('barChart', 'Outcome by channel', [652, 88, 612, 300],
        { Category: [c('Workflow', 'channel')], Series: [c('Workflow', 'outcome')], Y: [m('Workflows')] }),
      visual('clusteredColumnChart', 'Failure rate by channel', [16, 404, 404, 300],
        { Category: [c('Workflow', 'channel')], Y: [m('Failure Rate %')] }),
      visual('barChart', 'Outcome by product (lending)', [436, 404, 404, 300],
        { Category: [c('Workflow', 'product')], Series: [c('Workflow', 'outcome')], Y: [m('Workflows')] }),
      visual('barChart', 'Outcome by KYC level (onboarding)', [856, 404, 408, 300],
        { Category: [c('Workflow', 'kycLevel')], Series: [c('Workflow', 'outcome')], Y: [m('Workflows')] }),
    ],
  },
  {
    displayName: 'Time in state',
    visuals: [
      slicer('Workflow type', c('Transitions', 'workflowType'), [16, 12, 300, 64]),
      ...cardsRow(88, [
        ['Transitions', 'Transition Count'], ['SLA breaches', 'SLA Breaches'], ['SLA breach rate', 'SLA Breach Rate'],
        ['Invalid transitions', 'Invalid Transitions'], ['Unresolved outcomes', 'Unresolved Outcomes'],
      ]),
      visual('clusteredBarChart', 'Where workflows wait: average hours in state', [16, 214, 620, 240],
        { Category: [c('Transitions', 'fromState')], Y: [m('Avg Time In State (h)')] }),
      visual('clusteredBarChart', 'SLA breaches by state', [652, 214, 612, 240],
        { Category: [c('Transitions', 'fromState')], Y: [m('SLA Breaches')] }),
      visual('tableEx', 'State detail', [16, 470, 1248, 234],
        { Values: [c('Transitions', 'workflowType'), c('Transitions', 'fromState'), m('Transition Count'),
            m('Avg Time In State (h)'), m('SLA Breaches'), m('SLA Breach Rate')] }),
    ],
  },
  {
    // The drill-down source: a row here carries controlRecordId, which dataSelected hands to Angular.
    displayName: 'Workflows',
    visuals: [
      slicer('Workflow type', c('Workflow', 'workflowType'), [16, 12, 240, 64]),
      slicer('Status', c('Workflow', 'status'), [272, 12, 240, 64]),
      slicer('Outcome', c('Workflow', 'outcome'), [528, 12, 240, 64]),
      slicer('Channel', c('Workflow', 'channel'), [784, 12, 240, 64]),
      visual('tableEx', 'Workflows: select a row to open its live timeline', [16, 88, 1248, 616],
        { Values: [c('Workflow', 'controlRecordId'), c('Workflow', 'workflowType'), c('Workflow', 'status'),
            c('Workflow', 'currentState'), c('Workflow', 'outcome'), c('Workflow', 'channel'),
            c('Workflow', 'customerNumber'), c('Workflow', 'started'), c('Workflow', 'lastUpdated'),
            c('Workflow', 'transitions')] }),
    ],
  },
  {
    // Angular's "Show in report" filters Workflow[controlRecordId] and opens this page.
    displayName: 'Workflow detail',
    visuals: [
      slicer('Workflow', c('Workflow', 'controlRecordId'), [16, 12, 300, 64]),
      ...cardsRow(88, [
        ['Workflows in view', 'Workflows'], ['Transitions', 'Transition Count'],
        ['SLA breaches', 'SLA Breaches'], ['Invalid transitions', 'Invalid Transitions'],
      ]),
      visual('tableEx', 'Transitions from the lake (compacted Parquet)', [16, 214, 1248, 490],
        { Values: [c('Transitions', 'controlRecordId'), c('Transitions', 'eventTimestamp'),
            c('Transitions', 'eventType'), c('Transitions', 'fromState'), c('Transitions', 'toState'),
            m('Transition Count'), m('Avg Time In State (min)'), m('SLA Breaches'), c('Transitions', 'qualityFlag')] }),
    ],
  },
];

const order = [];
const generated = new Set();
for (const page of pages) {
  const pageId = id('page:' + page.displayName);
  order.push(pageId);
  generated.add(pageId);
  const dir = path.join(root, pageId);
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(path.join(dir, 'visuals'), { recursive: true });
  fs.writeFileSync(path.join(dir, 'page.json'), JSON.stringify({
    $schema: PAGE_SCHEMA, name: pageId, displayName: page.displayName, displayOption: 'FitToPage', height: 720, width: W,
  }, null, 2));
  page.visuals.forEach((v, index) => {
    const visualId = id(`visual:${page.displayName}:${index}:${v.title}`);
    const body = {
      $schema: VISUAL_SCHEMA,
      name: visualId,
      position: { ...v.position, z: index * 1000, tabOrder: index * 1000 },
      visual: {
        visualType: v.type,
        query: { queryState: v.queryState },
        ...(v.objects ? { objects: v.objects } : {}),
        visualContainerObjects: { title: [{ properties: { show: lit('true'), text: lit(`'${v.title.replace(/'/g, "''")}'`) } }] },
        drillFilterOtherVisuals: true,
      },
    };
    const vdir = path.join(dir, 'visuals', visualId);
    fs.mkdirSync(vdir, { recursive: true });
    fs.writeFileSync(path.join(vdir, 'visual.json'), JSON.stringify(body, null, 2));
  });
}

// Pages made by hand in Power BI Desktop are kept, after the generated ones.
const metaFile = path.join(root, 'pages.json');
const existing = JSON.parse(fs.readFileSync(metaFile, 'utf8')).pageOrder.filter((p) => !generated.has(p));
fs.writeFileSync(metaFile, JSON.stringify({ $schema: PAGES_SCHEMA, pageOrder: [...order, ...existing], activePageName: order[0] }, null, 2));
console.log(`Wrote ${pages.length} pages; kept ${existing.length} existing.`);
