import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  VIEWPORTS,
  SURFACE_SPECS,
  classifyAllowListCandidate,
  evaluateSurfaceCandidates,
  compareReportWithBaseline,
  formatCompactOffenderTable
} from './harness-rules.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

// 1) Screen-reader-only / offscreen-by-design elements (Rule 1a)
assert.equal(
  classifyAllowListCandidate(
    {
      selfBox: { position: 'absolute', leftCss: '-999em', rightCss: 'auto', left: -12987, right: -12887, width: 100, height: 10 },
      hasAriaLiveContainer: true
    },
    390
  ).ruleId,
  'sr-offscreen',
  '.monaco-aria-container / .monaco-alert offscreen must classify as sr-offscreen'
);

assert.equal(
  classifyAllowListCandidate(
    {
      selfBox: { position: 'static', leftCss: 'auto', rightCss: 'auto', left: -9985, right: -9970, width: 15, height: 18 },
      ancestorOffscreenBoxes: [
        { position: 'absolute', leftCss: '-10000px', rightCss: 'auto', left: -9985, right: -9950, width: 35, height: 18 }
      ],
      hasAriaLiveContainer: true
    },
    390
  ).ruleId,
  'sr-offscreen',
  'nested .monaco-count-badge inside .quick-input-visible-count must classify as sr-offscreen'
);

assert.equal(
  classifyAllowListCandidate(
    {
      selfBox: { position: 'absolute', clip: 'rect(1px, 1px, 1px, 1px)', clipPath: 'inset(50%)', width: 1, height: 1 },
      hasAriaLiveContainer: false
    },
    390
  ).ruleId,
  'sr-offscreen',
  'clip/clip-path sr-only element must classify as sr-offscreen'
);

// Visible .monaco-count-badge (not offscreen / not in aria-live) MUST NOT be allow-listed
assert.equal(
  classifyAllowListCandidate(
    {
      selfBox: { position: 'relative', leftCss: '0px', rightCss: 'auto', left: 375, right: 405, width: 30, height: 18, clip: 'auto', clipPath: 'none' },
      ancestorOffscreenBoxes: [],
      hasAriaLiveContainer: false
    },
    390
  ).allow,
  false,
  'visible overflowing badge must remain a real offender'
);

// 2) Invisible sash / orthogonal drag hit areas (Rule 1b)
assert.equal(
  classifyAllowListCandidate(
    {
      selfBox: { position: 'absolute', left: -20, right: 20, width: 40, height: 40, backgroundColor: 'rgba(0, 0, 0, 0)', backgroundImage: 'none' },
      isSashOrDragHandle: true,
      textLength: 0,
      hasMediaOrControlChild: false
    },
    390
  ).ruleId,
  'sash-hitarea',
  'invisible orthogonal-drag-handle must classify as sash-hitarea'
);

assert.equal(
  classifyAllowListCandidate(
    {
      selfBox: { position: 'absolute', left: 380, right: 410, width: 30, height: 40, backgroundColor: 'rgb(255, 0, 0)', backgroundImage: 'none' },
      isSashOrDragHandle: true,
      textLength: 0,
      hasMediaOrControlChild: false
    },
    390
  ).allow,
  false,
  'visible colored sash with non-transparent background must NOT be allow-listed'
);

// 3) evaluateSurfaceCandidates counts ignored separately from real offenders
const evaluated = evaluateSurfaceCandidates(
  {
    vw: 360,
    vh: 800,
    docScrollWidth: 360,
    extensionWebviewCount: 0,
    mobileUiHash: 'abc123',
    terminalTabText: [],
    overflowCandidates: [
      {
        kind: 'rect-overflow',
        desc: 'div.monaco-aria-container',
        message: 'div.monaco-aria-container: left=-12987 right=-12887 w=100 vw=360',
        selfBox: { position: 'absolute', leftCss: '-12987px', left: -12987, right: -12887, width: 100, height: 10 },
        hasAriaLiveContainer: true
      },
      {
        kind: 'rect-overflow',
        desc: 'div.orthogonal-drag-handle.start',
        message: 'div.orthogonal-drag-handle.start: left=-20 right=20 w=40 vw=360',
        selfBox: { position: 'absolute', left: -20, right: 20, width: 40, height: 40, backgroundColor: 'rgba(0, 0, 0, 0)', backgroundImage: 'none' },
        isSashOrDragHandle: true,
        textLength: 0,
        hasMediaOrControlChild: false
      },
      {
        kind: 'inner-clip',
        desc: 'div.watermark-container',
        message: 'div.watermark-container: scrollW=272 > clientW=190 (vw=360)',
        selfBox: { position: 'static', left: 20, right: 210, width: 190, height: 100 }
      }
    ],
    truncationCandidates: []
  },
  '01_empty_editor'
);

assert.equal(evaluated.totalIssueCount, 1, 'Only watermark-container should count as real offender');
assert.equal(evaluated.ignoredCount, 2, 'ARIA and sash hits should be counted under ignored');
assert.equal(evaluated.ignoredByRule['sr-offscreen'], 1);
assert.equal(evaluated.ignoredByRule['sash-hitarea'], 1);

// 4) Committed baseline comparison & compact table output
const baseline = JSON.parse(fs.readFileSync(path.join(__dirname, 'baseline-counts.json'), 'utf8'));
assert.equal(VIEWPORTS.length, 6);
assert.equal(SURFACE_SPECS.length, 12);
assert.equal(Object.keys(baseline.surfaces).length, 12);

const sampleReport = {
  mode: 'after',
  surfaces: [
    {
      viewport: 'p390',
      surface: '01_empty_editor',
      status: 'REACHED',
      ...evaluated
    },
    {
      viewport: 'l844',
      surface: '12_walkthrough_welcome',
      status: 'UNREACHED',
      unreachedReason: 'Walkthrough missing',
      totalIssueCount: 0,
      truncationCount: 0,
      ignoredCount: 0,
      ignoredByRule: {}
    }
  ],
  summary: {
    totalSurfaces: 2,
    reachedSurfaces: 1,
    unreachedSurfaces: 1,
    overflowSurfaces: 1,
    totalOverflowIssues: 1,
    totalTruncations: 0,
    totalIgnored: 2,
    ignoredByRule: { 'sr-offscreen': 1, 'sash-hitarea': 1, 'scroll-allowlist': 0 }
  }
};
sampleReport.baselineComparison = compareReportWithBaseline(sampleReport, baseline);
assert.equal(sampleReport.baselineComparison.sourceCommit, 'ce7957d');
assert.ok(sampleReport.baselineComparison.deltaIssues < 0);

const table = formatCompactOffenderTable(sampleReport);
assert.ok(table.includes('ignored=2 [sr=1, sash=1, scroll=0]'));
assert.ok(table.includes('UNREACHED'));
assert.ok(table.includes('div.watermark-container'));

console.log('HARNESS_RULES_UNIT_TEST_PASS: allow-lists, ignored accounting, UNREACHED tracking, and baseline diff verified.');
