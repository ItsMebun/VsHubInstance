// Pure allow-list classification, baseline comparison, and compact table formatting
// shared between capture-snapshots.mjs and harness unit tests.

export const VIEWPORTS = [
  { name: 'p360', width: 360, height: 800, dsf: 1.5 },
  { name: 'p390', width: 390, height: 844, dsf: 1.5 },
  { name: 'p412', width: 412, height: 915, dsf: 1.5 },
  { name: 't600', width: 600, height: 960, dsf: 1.25 },
  { name: 'l844', width: 844, height: 390, dsf: 1.5 },
  { name: 'l915', width: 915, height: 412, dsf: 1.25 }
];

export const SURFACE_SPECS = [
  {
    name: '01_empty_editor',
    reachedSelectors: ['.editor-group-watermark', '.part.editor > .content']
  },
  {
    name: '02_quick_open_palette',
    reachedSelectors: ['.quick-input-widget']
  },
  {
    name: '03_explorer_sidebar',
    reachedSelectors: [
      '.monaco-workbench:not(.nosidebar) .explorer-folders-view',
      '.monaco-workbench:not(.nosidebar) .part.sidebar .pane'
    ]
  },
  {
    name: '04_editor_file_find',
    reachedSelectors: ['.part.editor .monaco-editor']
  },
  {
    name: '05_extensions_sidebar',
    reachedSelectors: ['.monaco-workbench:not(.nosidebar) .extensions-viewlet']
  },
  {
    name: '06_scm_diff_editor',
    reachedSelectors: [
      '.part.editor .monaco-diff-editor',
      '.monaco-workbench:not(.nosidebar) .scm-view'
    ]
  },
  {
    name: '07_dialog_trust_modal',
    reachedSelectors: ['.monaco-dialog-box', '.part.panel .terminal-wrapper']
  },
  {
    name: '08_terminal_panel',
    reachedSelectors: ['.part.panel .terminal-wrapper']
  },
  {
    name: '09_settings_editor',
    reachedSelectors: ['.settings-editor']
  },
  {
    name: '10_keybindings_editor',
    reachedSelectors: ['.keybindings-editor']
  },
  {
    name: '11_extension_details',
    reachedSelectors: ['.extension-editor']
  },
  {
    name: '12_walkthrough_welcome',
    reachedSelectors: ['.gettingStartedContainer']
  }
];

// Explicit allow-list of containers permitted to scroll horizontally (with rationale).
export const SCROLL_ALLOW_LIST = [
  { selector: '.tabs-container', reason: 'Single-row horizontally scrollable editor tab strip' },
  { selector: '.editor-toolbars', reason: 'Horizontally scrollable editor actions toolbar beside tabs' },
  { selector: '.monaco-breadcrumbs', reason: 'Horizontally scrollable breadcrumb path bar' },
  { selector: '.part.statusbar > .right-items', reason: 'Touch-pannable status bar right-items strip' },
  { selector: '.monaco-editor .view-lines', reason: 'Code editor text viewport (intentional code lines)' },
  { selector: '.monaco-editor .lines-content', reason: 'Code editor horizontal scroll layer' },
  { selector: '.monaco-editor .overflow-guard', reason: 'Code editor internal scrollable guard' },
  { selector: '.xterm-screen', reason: 'Terminal PTY cell grid canvas' },
  { selector: '.xterm-viewport', reason: 'Terminal scrollback viewport' },
  { selector: '.monaco-keybinding-key', reason: 'Compact keycap token' },
  { selector: '.setting-item-modified-indicator', reason: '2px left gutter indicator' },
  { selector: '.monaco-inputbox > .ibwrapper > .input', reason: 'Single-line filter input box' },
  { selector: '.keybindings-table-container', reason: 'Horizontally scrollable Keyboard Shortcuts table preserving full Command names' },
  { selector: '.profile-associations-table', reason: 'Horizontally scrollable Profiles associations table' }
];

// Documented behavioral allow-list rules (logged separately under "ignored" for auditability).
export const DOCUMENTED_ALLOW_RULES = [
  {
    id: 'sr-offscreen',
    description:
      'Screen-reader-only / offscreen-by-design elements: position absolute/fixed with left or right beyond +-1000px, clip/clip-path rects, or aria-live announcement containers (including .monaco-aria-container, .monaco-alert, .quick-input-visible-count and nested .monaco-count-badge).'
  },
  {
    id: 'sash-hitarea',
    description:
      'Invisible VS Code split/corner sash hit areas (.orthogonal-drag-handle, .monaco-sash) when they contain no text, no media/interactive child, and have transparent background.'
  },
  {
    id: 'scroll-allowlist',
    description:
      'Documented horizontally scrollable UI strips and editor/terminal viewports in SCROLL_ALLOW_LIST.'
  }
];

function parsePxOffset(val) {
  if (typeof val !== 'string') return NaN;
  const trimmed = val.trim();
  if (!trimmed || trimmed === 'auto') return NaN;
  const n = Number.parseFloat(trimmed);
  return Number.isFinite(n) ? n : NaN;
}

export function isTransparentBgColor(bgColor) {
  if (!bgColor || typeof bgColor !== 'string') return true;
  const normalized = bgColor.trim().toLowerCase();
  if (normalized === 'transparent' || normalized === 'none') return true;
  const rgbaMatch = normalized.match(/^rgba\(\s*[\d.]+\s*,\s*[\d.]+\s*,\s*[\d.]+\s*,\s*([\d.]+)\s*\)$/);
  if (rgbaMatch) {
    return Number.parseFloat(rgbaMatch[1]) === 0;
  }
  const rgbaSpaceMatch = normalized.match(/^rgba?\([^/]+\/\s*([\d.]+)(%?)\s*\)$/);
  if (rgbaSpaceMatch) {
    return Number.parseFloat(rgbaSpaceMatch[1]) === 0;
  }
  return false;
}

export function isClippedSrRect(clip, clipPath) {
  if (typeof clip === 'string') {
    const c = clip.trim().toLowerCase();
    if (c.startsWith('rect(')) {
      return true;
    }
  }
  if (typeof clipPath === 'string') {
    const cp = clipPath.trim().toLowerCase();
    if (
      cp !== 'none' &&
      (cp.startsWith('inset(50%') || cp.startsWith('inset(100%') || cp.startsWith('rect(') || cp.startsWith('polygon(0px 0px'))
    ) {
      return true;
    }
  }
  return false;
}

export function isBoxOffscreenSrStyle(box, vw) {
  if (!box) return false;
  const positioned = box.position === 'absolute' || box.position === 'fixed';
  if (isClippedSrRect(box.clip, box.clipPath) && (positioned || (box.width <= 2 && box.height <= 2))) {
    return true;
  }
  if (!positioned) return false;

  const leftPx = parsePxOffset(box.leftCss);
  const rightPx = parsePxOffset(box.rightCss);
  if (Number.isFinite(leftPx) && Math.abs(leftPx) >= 1000) return true;
  if (Number.isFinite(rightPx) && Math.abs(rightPx) >= 1000) return true;
  if (Number.isFinite(box.left) && box.left <= -1000) return true;
  if (Number.isFinite(box.right) && box.right <= -1000) return true;
  if (Number.isFinite(box.left) && box.left >= vw + 1000) return true;
  if (Number.isFinite(box.right) && box.right >= vw + 1000) return true;
  return false;
}

/**
 * Evaluates a candidate DOM issue element against DOCUMENTED_ALLOW_RULES.
 * Returns { allow: true, ruleId, detail } or { allow: false }.
 *
 * Candidate fields:
 * - selfBox: { position, leftCss, rightCss, left, right, width, height, clip, clipPath, ariaLive, backgroundColor, backgroundImage }
 * - ancestorOffscreenBoxes: Array<same box fields for ancestors>
 * - hasAriaLiveContainer: boolean (element or ancestor has [aria-live] != 'off')
 * - isSashOrDragHandle: boolean (el.matches('.orthogonal-drag-handle, .monaco-sash'))
 * - textLength: number
 * - hasMediaOrControlChild: boolean
 * - matchesScrollAllowList: boolean
 */
export function classifyAllowListCandidate(candidate, vw) {
  if (!candidate) return { allow: false };
  const selfBox = candidate.selfBox || {};

  // Rule 1a: Screen-reader-only / offscreen-by-design (self or positioned offscreen/clipped ancestor)
  if (isBoxOffscreenSrStyle(selfBox, vw)) {
    return {
      allow: true,
      ruleId: 'sr-offscreen',
      reason: 'positioned offscreen (>+-1000px) or sr-only clip/clip-path'
    };
  }
  const offscreenAncestors = candidate.ancestorOffscreenBoxes || [];
  for (const anc of offscreenAncestors) {
    if (isBoxOffscreenSrStyle(anc, vw)) {
      return {
        allow: true,
        ruleId: 'sr-offscreen',
        reason: 'descendant of offscreen/clipped sr-only container'
      };
    }
  }
  if (candidate.hasAriaLiveContainer) {
    return {
      allow: true,
      ruleId: 'sr-offscreen',
      reason: 'aria-live announcement container'
    };
  }

  // Rule 1b: VS Code invisible sash / orthogonal drag hit areas
  if (
    candidate.isSashOrDragHandle &&
    (candidate.textLength || 0) === 0 &&
    !candidate.hasMediaOrControlChild &&
    isTransparentBgColor(selfBox.backgroundColor) &&
    (!selfBox.backgroundImage || selfBox.backgroundImage === 'none')
  ) {
    return {
      allow: true,
      ruleId: 'sash-hitarea',
      reason: 'invisible sash/orthogonal-drag-handle hit area with no visible content'
    };
  }

  // Rule 1c: Documented intentional horizontal scroll containers
  if (candidate.matchesScrollAllowList) {
    return {
      allow: true,
      ruleId: 'scroll-allowlist',
      reason: candidate.scrollAllowReason || 'SCROLL_ALLOW_LIST container'
    };
  }

  return { allow: false };
}

/**
 * Summarizes raw DOM candidate observations returned from page.evaluate()
 * into real offenders, allow-listed ignored hits, and real truncations.
 */
export function evaluateSurfaceCandidates(raw, surfaceName) {
  const vw = raw.vw;
  const issues = [];
  const ignoredSamples = [];
  const ignoredByRule = {
    'sr-offscreen': 0,
    'sash-hitarea': 0,
    'scroll-allowlist': 0
  };
  const seenIssueKeys = new Set();
  const seenIgnoredKeys = new Set();
  let totalIssueCount = 0;
  let ignoredCount = 0;

  if (raw.docScrollWidth > vw + 1) {
    totalIssueCount += 1;
    issues.push(`documentElement.scrollWidth=${raw.docScrollWidth} > vw=${vw}`);
  }

  const recordIgnored = (ruleId, desc, message) => {
    const iKey = `${ruleId}:${desc}`;
    if (seenIgnoredKeys.has(iKey)) return;
    seenIgnoredKeys.add(iKey);
    ignoredCount += 1;
    ignoredByRule[ruleId] = (ignoredByRule[ruleId] || 0) + 1;
    if (ignoredSamples.length < 12) {
      ignoredSamples.push({ ruleId, selector: desc, message });
    }
  };

  for (const item of raw.overflowCandidates || []) {
    const decision = classifyAllowListCandidate(item, vw);
    if (decision.allow) {
      recordIgnored(decision.ruleId, item.desc, `${item.kind} ${item.message}`);
      continue;
    }
    const key = `${item.kind}:${item.desc}`;
    if (!seenIssueKeys.has(key)) {
      seenIssueKeys.add(key);
      totalIssueCount += 1;
      if (issues.length < 20) {
        issues.push(`${item.kind} ${item.message}`);
      }
    }
  }

  const truncations = [];
  const seenTruncKeys = new Set();
  for (const item of raw.truncationCandidates || []) {
    // Do not count SR-offscreen / sash hit areas as visible UI label truncations,
    // but track SR items cleanly if they were candidates.
    const decision = classifyAllowListCandidate(item, vw);
    if (decision.allow && (decision.ruleId === 'sr-offscreen' || decision.ruleId === 'sash-hitarea')) {
      recordIgnored(decision.ruleId, item.desc, `trunc ${item.desc} "${item.text}"`);
      continue;
    }
    const tKey = `${item.desc}:${item.text.slice(0, 32)}`;
    if (!seenTruncKeys.has(tKey)) {
      seenTruncKeys.add(tKey);
      truncations.push({
        surface: surfaceName,
        selector: item.desc,
        clientWidth: item.clientWidth,
        scrollWidth: item.scrollWidth,
        text: item.text.slice(0, 64)
      });
    }
  }

  return {
    vw: raw.vw,
    vh: raw.vh,
    scrollWidth: raw.docScrollWidth,
    extensionWebviewCount: raw.extensionWebviewCount,
    mobileUiHash: raw.mobileUiHash,
    terminalTabText: raw.terminalTabText,
    issues,
    totalIssueCount,
    ignoredCount,
    ignoredByRule,
    ignoredSamples,
    truncationCount: truncations.length,
    truncationSamples: truncations.slice(0, 12)
  };
}

export function compareReportWithBaseline(report, baseline) {
  if (!baseline || typeof baseline !== 'object') return null;
  const afterSurfaces = report.surfaces || [];
  const count = afterSurfaces.length;
  const agg = baseline.beforeSummary || {};
  const baseTotalSurfaces = agg.totalSurfaces || 72;
  const baseIssuesPerSurf = baseTotalSurfaces > 0 ? (agg.totalOverflowIssues || 0) / baseTotalSurfaces : 0;
  const baseTruncPerSurf = baseTotalSurfaces > 0 ? (agg.totalTruncations || 0) / baseTotalSurfaces : 0;

  const perSurfaceDiffs = [];
  const granular = baseline.byViewportSurface || null;
  if (granular) {
    for (const s of afterSurfaces) {
      const prev = granular[s.viewport]?.[s.surface];
      if (prev) {
        perSurfaceDiffs.push({
          viewport: s.viewport,
          surface: s.surface,
          beforeIssues: prev.totalIssueCount,
          afterIssues: s.totalIssueCount,
          deltaIssues: s.totalIssueCount - prev.totalIssueCount,
          beforeTrunc: prev.truncationCount,
          afterTrunc: s.truncationCount,
          deltaTrunc: s.truncationCount - prev.truncationCount
        });
      }
    }
  }

  const expectedBeforeIssuesForRun = perSurfaceDiffs.length === count && count > 0
    ? perSurfaceDiffs.reduce((acc, d) => acc + d.beforeIssues, 0)
    : Math.round(baseIssuesPerSurf * count);
  const expectedBeforeTruncForRun = perSurfaceDiffs.length === count && count > 0
    ? perSurfaceDiffs.reduce((acc, d) => acc + d.beforeTrunc, 0)
    : Math.round(baseTruncPerSurf * count);

  return {
    sourceCommit: baseline.sourceCommit || 'unknown',
    granularity: perSurfaceDiffs.length > 0 ? 'per-viewport-surface' : 'normalized-aggregate',
    capturedSurfaces: count,
    baselineBeforeIssuesNormalized: expectedBeforeIssuesForRun,
    baselineBeforeTruncNormalized: expectedBeforeTruncForRun,
    afterRealIssues: report.summary.totalOverflowIssues,
    afterTruncations: report.summary.totalTruncations,
    afterIgnored: report.summary.totalIgnored,
    deltaIssues: report.summary.totalOverflowIssues - expectedBeforeIssuesForRun,
    deltaTruncations: report.summary.totalTruncations - expectedBeforeTruncForRun,
    perSurfaceDiffs
  };
}

export function formatCompactOffenderTable(report) {
  const lines = [];
  const s = report.summary;
  lines.push(
    `SNAPSHOTS[${report.mode}]: ${s.totalSurfaces} surfaces (${s.reachedSurfaces} reached, ${s.unreachedSurfaces} UNREACHED) | ` +
    `realOverflowSurfaces=${s.overflowSurfaces} (realIssues=${s.totalOverflowIssues}) | ` +
    `truncations=${s.totalTruncations} | ignored=${s.totalIgnored} ` +
    `[sr=${s.ignoredByRule?.['sr-offscreen'] || 0}, sash=${s.ignoredByRule?.['sash-hitarea'] || 0}, scroll=${s.ignoredByRule?.['scroll-allowlist'] || 0}]`
  );

  if (report.baselineComparison) {
    const b = report.baselineComparison;
    lines.push(
      `BASELINE_COMPARE (${b.sourceCommit}, ${b.granularity}, ${b.capturedSurfaces} surfaces): ` +
      `beforeIssues~=${b.baselineBeforeIssuesNormalized} -> afterReal=${b.afterRealIssues} (${b.deltaIssues >= 0 ? '+' : ''}${b.deltaIssues}) | ` +
      `beforeTrunc~=${b.baselineBeforeTruncNormalized} -> afterTrunc=${b.afterTruncations} (${b.deltaTruncations >= 0 ? '+' : ''}${b.deltaTruncations})`
    );
  }

  const interesting = (report.surfaces || []).filter(
    (row) => row.status === 'UNREACHED' || row.totalIssueCount > 0 || row.truncationCount > 0
  );
  if (interesting.length === 0) {
    lines.push('  OFFENDER_TABLE: 0 unreached surfaces, 0 real overflow offenders, 0 truncations.');
  } else {
    lines.push('  Viewport | Surface                 | Status    | Real | Trunc | Ignored(sr/sash/scr) | Top Offender');
    lines.push('  ---------+-------------------------+-----------+------+-------+----------------------+-----------------------------');
    for (const row of interesting) {
      const r = row.ignoredByRule || {};
      const ignCol = `${row.ignoredCount || 0}(${r['sr-offscreen'] || 0}/${r['sash-hitarea'] || 0}/${r['scroll-allowlist'] || 0})`;
      const topNote =
        row.status === 'UNREACHED'
          ? `UNREACHED: ${row.unreachedReason || 'selector missing'}`
          : (row.issues?.[0] || row.truncationSamples?.[0]?.text || '').slice(0, 72);
      lines.push(
        `  ${row.viewport.padEnd(8)} | ${row.surface.padEnd(23)} | ${(row.status || 'REACHED').padEnd(9)} | ` +
        `${String(row.totalIssueCount).padStart(4)} | ${String(row.truncationCount).padStart(5)} | ` +
        `${ignCol.padEnd(20)} | ${topNote}`
      );
    }
  }
  return lines.join('\n');
}
