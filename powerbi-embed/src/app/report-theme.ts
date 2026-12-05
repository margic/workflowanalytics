/**
 * The Power BI report theme this app applies when it embeds the report. The report runs in an iframe that
 * CSS cannot reach, so the design tokens in styles.css are repeated here as a theme. Keep the two in step.
 *
 * Power BI draws visuals in its own fonts (Segoe UI), whatever the shell uses.
 */
const bg = '#0B1120';
const panel = '#0F172A';
const line = '#1E293B';
const lineStrong = '#334155';
const text = '#F8FAFC';
const soft = '#CBD5E1';
const muted = '#94A3B8';
const sky = '#38BDF8';
const teal = '#2DD4BF';
const amber = '#FBBF24';
const green = '#34D399';
const rose = '#FB7185';
const purple = '#C084FC';
const orange = '#FB923C';

const solid = (color: string) => ({ solid: { color } });

export const reportTheme = {
  name: 'Workflow analytics (dark)',
  dataColors: [sky, amber, teal, purple, rose, green, orange, muted],
  good: green,
  neutral: amber,
  bad: rose,
  maximum: sky,
  center: lineStrong,
  minimum: line,
  foreground: text,
  foregroundNeutralSecondary: soft,
  foregroundNeutralTertiary: muted,
  background: panel,
  backgroundLight: line,
  backgroundNeutral: lineStrong,
  tableAccent: sky,
  hyperlink: sky,
  textClasses: {
    callout: { color: text },
    title: { color: text },
    header: { color: soft },
    label: { color: soft },
  },
  visualStyles: {
    page: {
      '*': {
        // Opaque, in the shell's own colour, so the area around the visuals is dark even where the
        // browser will not make the iframe transparent.
        background: [{ color: solid(bg), transparency: 0 }],
        outspace: [{ color: solid(bg), transparency: 0 }],
      },
    },
    // A card's title already names the figure. Its category label repeats the measure name under the
    // value, where the card is too short to show it whole.
    card: {
      '*': {
        categoryLabels: [{ show: false }],
      },
    },
    '*': {
      '*': {
        background: [{ show: true, color: solid(panel), transparency: 0 }],
        border: [{ show: true, color: solid(line), radius: 10 }],
        visualHeader: [{ foreground: solid(muted), background: solid(panel), border: solid(line) }],
      },
    },
  },
};
