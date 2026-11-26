import { execFileSync, spawn } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
import {
  VIEWPORTS,
  SURFACE_SPECS,
  SCROLL_ALLOW_LIST,
  DOCUMENTED_ALLOW_RULES,
  evaluateSurfaceCandidates,
  compareReportWithBaseline,
  formatCompactOffenderTable
} from './harness-rules.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '../..');
const manifestLock = JSON.parse(fs.readFileSync(path.join(repoRoot, 'server-manifest.lock'), 'utf8'));
const vscTag = manifestLock.vscodium_tag;

function normalizeViewportToken(token) {
  const key = token.trim().toLowerCase();
  const matched = VIEWPORTS.find((v) => v.name.toLowerCase() === key || `${v.width}x${v.height}` === key);
  return matched ? matched.name : token.trim();
}

function parseArgs() {
  const args = {
    mode: 'after',
    out: path.join(__dirname, 'snapshots/after'),
    allowOverflow: false,
    allowUnreached: false,
    viewports: null,
    baseline: null,
    writeBaseline: null
  };
  for (const arg of process.argv.slice(2)) {
    if (arg.startsWith('--mode=')) args.mode = arg.slice(7);
    else if (arg.startsWith('--out=')) args.out = path.resolve(process.cwd(), arg.slice(6));
    else if (arg === '--allow-overflow') args.allowOverflow = true;
    else if (arg === '--allow-unreached') args.allowUnreached = true;
    else if (arg.startsWith('--viewports=')) {
      args.viewports = arg
        .slice(12)
        .split(',')
        .map(normalizeViewportToken)
        .filter(Boolean);
    } else if (arg.startsWith('--baseline=')) {
      args.baseline = path.resolve(process.cwd(), arg.slice(11));
    } else if (arg.startsWith('--write-baseline=')) {
      args.writeBaseline = path.resolve(process.cwd(), arg.slice(17));
    }
  }
  return args;
}

function detectWebpEncoder() {
  for (const bin of ['cwebp', 'ffmpeg']) {
    try {
      execFileSync('which', [bin], { stdio: 'ignore' });
      return bin;
    } catch {
      // try next
    }
  }
  return null;
}

function writeSnapshotImage(pngBuffer, outBasePath, webpEncoder) {
  if (!webpEncoder) {
    const pngPath = `${outBasePath}.png`;
    fs.writeFileSync(pngPath, pngBuffer);
    return path.basename(pngPath);
  }
  const tmpPng = `${outBasePath}.tmp.png`;
  const webpPath = `${outBasePath}.webp`;
  fs.writeFileSync(tmpPng, pngBuffer);
  try {
    if (webpEncoder === 'cwebp') {
      execFileSync('cwebp', ['-quiet', '-q', '72', '-m', '4', tmpPng, '-o', webpPath], { stdio: 'ignore' });
    } else {
      execFileSync('ffmpeg', ['-y', '-loglevel', 'error', '-i', tmpPng, '-c:v', 'libwebp', '-quality', '72', webpPath], {
        stdio: 'ignore'
      });
    }
  } finally {
    fs.rmSync(tmpPng, { force: true });
  }
  return path.basename(webpPath);
}

function getFreePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      srv.close((err) => (err ? reject(err) : resolve(addr.port)));
    });
    srv.on('error', reject);
  });
}

function ensureX64ServerExtracted() {
  const tarName = `vscodium-reh-web-linux-x64-${vscTag}.tar.gz`;
  const tarPath = path.join(repoRoot, '.cache/server-download', tarName);
  if (!fs.existsSync(tarPath)) {
    throw new Error(`Missing x64 server tarball at ${tarPath}. Download ${tarName} first.`);
  }
  const serverDir = path.join(repoRoot, '.cache/server-x64', vscTag);
  const serverMain = path.join(serverDir, 'out/server-main.js');
  if (!fs.existsSync(serverMain)) {
    fs.rmSync(serverDir, { recursive: true, force: true });
    fs.mkdirSync(serverDir, { recursive: true });
    execFileSync('tar', ['-xzf', tarPath, '-C', serverDir, '--strip-components=1'], { stdio: 'inherit' });
    if (!fs.existsSync(serverMain)) {
      execFileSync('tar', ['-xzf', tarPath, '-C', serverDir], { stdio: 'inherit' });
    }
  }
  if (!fs.existsSync(serverMain)) {
    throw new Error(`out/server-main.js not found after extracting ${tarPath}`);
  }
  return serverDir;
}

function copyDirRecursive(src, dest) {
  if (!fs.existsSync(src)) return;
  fs.mkdirSync(dest, { recursive: true });
  for (const entry of fs.readdirSync(src, { withFileTypes: true })) {
    const srcPath = path.join(src, entry.name);
    const destPath = path.join(dest, entry.name);
    if (entry.isDirectory()) copyDirRecursive(srcPath, destPath);
    else fs.copyFileSync(srcPath, destPath);
  }
}

function createSampleWorkspace(rootDir) {
  const ws = path.join(rootDir, 'sample-workspace');
  fs.mkdirSync(path.join(ws, 'src'), { recursive: true });
  fs.writeFileSync(
    path.join(ws, 'README.md'),
    '# Mobile Workbench Demo\n\nSample workspace for VSCodium mobile layout snapshots.\n'
  );
  fs.writeFileSync(
    path.join(ws, 'src/index.ts'),
    [
      'export interface Config {',
      '  readonly host: string;',
      '  readonly port: number;',
      '  readonly enableTouchOptimizations: boolean;',
      '}',
      '',
      'export function formatServerUrl(cfg: Config): string {',
      '  return `http://${cfg.host}:${cfg.port}/?touch=${cfg.enableTouchOptimizations}`;',
      '}',
      '',
      'const defaultConfig: Config = { host: "127.0.0.1", port: 8080, enableTouchOptimizations: true };',
      'console.log(formatServerUrl(defaultConfig));',
      ''
    ].join('\n')
  );
  fs.writeFileSync(
    path.join(ws, 'package.json'),
    JSON.stringify({ name: 'sample-workspace', version: '1.0.0', private: true }, null, 2) + '\n'
  );
  try {
    execFileSync('git', ['init', '-q'], { cwd: ws });
    execFileSync('git', ['config', 'user.email', 'demo@example.com'], { cwd: ws });
    execFileSync('git', ['config', 'user.name', 'Demo'], { cwd: ws });
    execFileSync('git', ['add', '.'], { cwd: ws });
    execFileSync('git', ['commit', '-q', '-m', 'Initial commit'], { cwd: ws });
    fs.appendFileSync(
      path.join(ws, 'src/index.ts'),
      'export const mobileDiffVerificationMarker = "inline-diff-check-line";\n'
    );
  } catch {
    // git optional
  }
  return ws;
}

async function waitForServerReady(port, serverLogs, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  const url = `http://127.0.0.1:${port}/version`;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url);
      if (res.ok) return;
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 300));
  }
  throw new Error(`Timed out waiting for VSCodium server on 127.0.0.1:${port}\nLogs:\n${serverLogs.join('')}`);
}

/**
 * Collects raw DOM overflow & truncation candidates inside page.evaluate(),
 * then delegates classification into real vs documented allow-listed ("ignored")
 * buckets to evaluateSurfaceCandidates() in harness-rules.mjs.
 */
async function measureOverflowAndTruncation(page, surfaceName) {
  const raw = await page.evaluate(({ scrollAllowList }) => {
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const docScrollWidth = document.documentElement.scrollWidth;
    const overflowCandidates = [];
    const truncationCandidates = [];

    function describeEl(el) {
      const tag = el.tagName.toLowerCase();
      const cls =
        typeof el.className === 'string' && el.className.trim()
          ? '.' + el.className.trim().split(/\s+/).slice(0, 3).join('.')
          : '';
      return `${tag}${cls}`;
    }

    function readBox(el, style, rect) {
      return {
        position: style.position,
        leftCss: style.left,
        rightCss: style.right,
        left: rect.left,
        right: rect.right,
        width: rect.width,
        height: rect.height,
        clip: style.clip,
        clipPath: style.clipPath,
        backgroundColor: style.backgroundColor,
        backgroundImage: style.backgroundImage
      };
    }

    function collectRuleMetadata(el, selfStyle, selfRect) {
      const selfBox = readBox(el, selfStyle, selfRect);
      const ancestorOffscreenBoxes = [];
      let hasAriaLiveContainer = false;
      let scrollAllowReason = null;

      let cur = el;
      while (cur && cur.nodeType === 1) {
        const liveAttr = cur.getAttribute('aria-live');
        if (liveAttr && liveAttr !== 'off') {
          hasAriaLiveContainer = true;
        }
        if (!scrollAllowReason) {
          for (const entry of scrollAllowList) {
            if (cur.matches(entry.selector)) {
              scrollAllowReason = entry.reason;
              break;
            }
          }
        }
        if (cur !== el) {
          const st = getComputedStyle(cur);
          const rc = cur.getBoundingClientRect();
          if (
            st.position === 'absolute' ||
            st.position === 'fixed' ||
            (st.clip && st.clip !== 'auto') ||
            (st.clipPath && st.clipPath !== 'none')
          ) {
            ancestorOffscreenBoxes.push(readBox(cur, st, rc));
          }
        }
        cur = cur.parentElement;
      }

      const isSashOrDragHandle = el.matches('.orthogonal-drag-handle, .monaco-sash');
      const textLength = (el.textContent || '').trim().length;
      const hasMediaOrControlChild = Boolean(el.querySelector('img, svg, canvas, video, input, button, a'));

      return {
        selfBox,
        ancestorOffscreenBoxes,
        hasAriaLiveContainer,
        isSashOrDragHandle,
        textLength,
        hasMediaOrControlChild,
        matchesScrollAllowList: Boolean(scrollAllowReason),
        scrollAllowReason
      };
    }

    const all = document.querySelectorAll('*');
    for (const el of all) {
      const style = getComputedStyle(el);
      if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') === 0) {
        continue;
      }
      if (el.closest('[aria-hidden="true"]')) continue;
      if (el.closest('.monaco-workbench.nosidebar .part.sidebar')) continue;
      if (el.closest('.part.panel') && el.closest('.part.panel').getBoundingClientRect().height === 0) continue;
      if (el.closest('.monaco-editor .view-line')) continue;

      const r = el.getBoundingClientRect();
      if (r.width < 1 || r.height < 1) continue;
      if (r.bottom < -2 || r.top > vh + 2) continue;

      const desc = describeEl(el);
      let meta = null;
      const getMeta = () => {
        if (!meta) meta = collectRuleMetadata(el, style, r);
        return meta;
      };

      // 1) Visible rect outside horizontal viewport bounds
      if (r.right > vw + 1 || r.left < -1) {
        if (!el.closest('.vsc-drawer-closed')) {
          overflowCandidates.push({
            kind: 'rect-overflow',
            desc,
            message: `${desc}: left=${Math.round(r.left)} right=${Math.round(r.right)} w=${Math.round(r.width)} vw=${vw}`,
            ...getMeta()
          });
        }
      }

      // 2) Internal horizontal overflow / clipped container
      if (el.clientWidth > 16 && el.scrollWidth > el.clientWidth + 2) {
        const isEllipsis = style.textOverflow === 'ellipsis' && style.whiteSpace === 'nowrap';
        if (!isEllipsis) {
          const hasOverflowChild = Array.from(el.children).some(
            (ch) => ch.clientWidth > 16 && ch.scrollWidth > ch.clientWidth + 2
          );
          if (
            !hasOverflowChild ||
            el.matches('.setting-item-description, .setting-item-markdown, .settings-tree-container, .monaco-tl-row')
          ) {
            const sampleText = (el.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 48);
            overflowCandidates.push({
              kind: 'inner-clip',
              desc,
              message: `${desc}: scrollW=${el.scrollWidth} > clientW=${el.clientWidth} (vw=${vw}) "${sampleText}"`,
              ...getMeta()
            });
          }
        }
      }

      // 3) Truncation detector on sidebar labels, view titles, list rows, extension items, keybindings
      if (
        el.clientWidth > 0 &&
        el.scrollWidth > el.clientWidth + 2 &&
        (style.textOverflow === 'ellipsis' || style.overflowX === 'hidden' || style.overflow === 'hidden') &&
        el.closest('.part.sidebar, .monaco-list-row, .composite.title, .pane-header, .extension-list-item')
      ) {
        const txt = (el.textContent || '').trim().replace(/\s+/g, ' ');
        if (txt.length > 0 && txt.length < 160) {
          truncationCandidates.push({
            desc,
            clientWidth: el.clientWidth,
            scrollWidth: el.scrollWidth,
            text: txt.slice(0, 64),
            ...getMeta()
          });
        }
      }
    }

    let extensionWebviewCount = 0;
    if (document.querySelector('.extension-editor')) {
      extensionWebviewCount = document.querySelectorAll('iframe.webview').length;
    }
    const mobileUiHash = document.documentElement.dataset.mobileUi || null;
    const terminalTabText = Array.from(
      document.querySelectorAll('.terminal-tabs-entry .label-name, .single-terminal-tab .monaco-icon-name-container, .part.panel .single-terminal-tab')
    )
      .map((n) => (n.textContent || '').trim())
      .filter(Boolean)
      .slice(0, 3);

    return {
      vw,
      vh,
      docScrollWidth,
      extensionWebviewCount,
      mobileUiHash,
      terminalTabText,
      overflowCandidates,
      truncationCandidates
    };
  }, {
    scrollAllowList: SCROLL_ALLOW_LIST
  });

  return evaluateSurfaceCandidates(raw, surfaceName);
}

async function focusTopWorkbench(page) {
  await page
    .evaluate(() => {
      window.focus();
      const active = document.activeElement;
      if (active && active.tagName === 'IFRAME') {
        active.blur();
      }
      if (document.body && typeof document.body.focus === 'function') {
        document.body.focus();
      }
    })
    .catch(() => {});
  await page.locator('.part.statusbar').first().click({ position: { x: 4, y: 4 }, force: true }).catch(() => {});
}

async function openQuickInput(page, shortTimeoutMs = 2500) {
  await focusTopWorkbench(page);
  await page.keyboard.press('Escape').catch(() => {});
  await page.waitForTimeout(80);
  await page.keyboard.press('F1');
  try {
    await page.waitForSelector('.quick-input-widget', { state: 'visible', timeout: shortTimeoutMs });
    return true;
  } catch {
    // Retry once via Control+Shift+P after refocusing a top-frame chrome region
    await focusTopWorkbench(page);
    await page.keyboard.press('Control+Shift+P').catch(() => {});
    await page.waitForSelector('.quick-input-widget', { state: 'visible', timeout: shortTimeoutMs });
    return true;
  }
}

async function runCommandPalette(page, commandLabel, opts = {}) {
  await openQuickInput(page, opts.timeoutMs || 2500);
  await page.waitForTimeout(140);
  await page.keyboard.type(commandLabel, { delay: 10 });
  await page.waitForTimeout(380);
  if (opts.exactMatch) {
    const exactRow = page
      .locator('.quick-input-list-row', { hasText: commandLabel })
      .first();
    if (await exactRow.count()) {
      await exactRow.click();
      await page.waitForTimeout(450);
      return;
    }
  }
  await page.keyboard.press('Enter');
  await page.waitForTimeout(500);
}

async function openWalkthroughWelcome(page) {
  const walkthrough = page.locator('.gettingStartedContainer').first();
  if (await walkthrough.isVisible().catch(() => false)) {
    return;
  }

  // Leave any webview iframe tab first so top-level keybindings receive focus without delay
  const closeActiveTab = page.locator('.editor-group-container .tab.active .tab-actions .codicon-close').first();
  if (await closeActiveTab.isVisible().catch(() => false)) {
    await closeActiveTab.click({ force: true }).catch(() => {});
    await page.waitForTimeout(250);
    if (await walkthrough.isVisible().catch(() => false)) {
      return;
    }
  }

  await runCommandPalette(page, 'Help: Welcome', { exactMatch: true, timeoutMs: 2500 });
  await walkthrough.waitFor({ state: 'visible', timeout: 5000 });
}

async function trustWorkspaceIfDialogVisible(page) {
  const trustBtn = page.locator('.monaco-dialog-box .monaco-button', { hasText: /Trust/i }).first();
  if (await trustBtn.count()) {
    await trustBtn.click();
    await page.waitForTimeout(700);
    return true;
  }
  return false;
}

async function checkSurfaceReached(page, surfaceName) {
  const spec = SURFACE_SPECS.find((s) => s.name === surfaceName);
  if (!spec) {
    return { reached: false, reason: `Unknown surface spec: ${surfaceName}` };
  }
  for (const sel of spec.reachedSelectors) {
    const visible = await page.locator(sel).first().isVisible().catch(() => false);
    if (visible) {
      return { reached: true, matchedSelector: sel, reason: null };
    }
  }
  return {
    reached: false,
    matchedSelector: null,
    reason: `None of [${spec.reachedSelectors.join(', ')}] became visible`
  };
}

async function main() {
  const {
    mode,
    out,
    allowOverflow,
    allowUnreached,
    viewports: vpFilter,
    baseline: baselinePath,
    writeBaseline: writeBaselinePath
  } = parseArgs();

  fs.mkdirSync(out, { recursive: true });
  const webpEncoder = detectWebpEncoder();

  const serverDir = ensureX64ServerExtracted();
  const tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'vsc-snap-'));
  const userDataDir = path.join(tempRoot, 'user-data');
  const serverDataDir = path.join(tempRoot, 'server-data');
  const extDir = path.join(tempRoot, 'extensions');
  const homeDir = path.join(tempRoot, 'home');
  const tmpDir = path.join(tempRoot, 'tmp');
  const ipcDir = path.join(tempRoot, 'ipc');
  for (const d of [userDataDir, serverDataDir, extDir, homeDir, tmpDir, ipcDir]) {
    fs.mkdirSync(d, { recursive: true });
  }
  const workspaceDir = createSampleWorkspace(tempRoot);

  const mobileCssPath = path.join(repoRoot, 'app/src/main/assets/shim/workbench-mobile.css');
  const mobileJsPath = path.join(repoRoot, 'app/src/main/assets/shim/workbench-mobile.js');
  const mobileDefaultsPath = path.join(repoRoot, 'app/src/main/assets/shim/mobile-defaults.json');
  const shimPath = path.join(repoRoot, 'app/src/main/assets/shim/preload-platform-shim.js');

  let mobileCss = '';
  let mobileJs = '';
  let mobileUiHash = '';

  if (mode === 'after') {
    if (fs.existsSync(mobileDefaultsPath)) {
      const defaultsJson = fs.readFileSync(mobileDefaultsPath, 'utf8');
      fs.mkdirSync(path.join(userDataDir, 'User'), { recursive: true });
      fs.writeFileSync(path.join(userDataDir, 'User/settings.json'), defaultsJson);
      fs.mkdirSync(path.join(serverDataDir, 'data/Machine'), { recursive: true });
      fs.writeFileSync(path.join(serverDataDir, 'data/Machine/settings.json'), defaultsJson);
    }
    const themesExtSrc = path.join(repoRoot, 'app/src/main/assets/extensions/vscodium-mobile-themes');
    if (fs.existsSync(themesExtSrc)) {
      copyDirRecursive(themesExtSrc, path.join(extDir, 'vscodium-mobile-themes'));
    }
    const openFolderExtSrc = path.join(repoRoot, 'app/src/main/assets/extensions/vscodium-open-folder');
    if (fs.existsSync(openFolderExtSrc)) {
      copyDirRecursive(openFolderExtSrc, path.join(extDir, 'vscodium-open-folder'));
    }
    if (fs.existsSync(mobileCssPath)) mobileCss = fs.readFileSync(mobileCssPath, 'utf8');
    if (fs.existsSync(mobileJsPath)) mobileJs = fs.readFileSync(mobileJsPath, 'utf8');
    mobileUiHash = crypto
      .createHash('sha256')
      .update(mobileCss)
      .update('\n')
      .update(mobileJs)
      .digest('hex')
      .slice(0, 12);
  }

  const port = await getFreePort();
  const token = crypto.randomBytes(16).toString('hex');
  const tokenFile = path.join(tempRoot, 'token.txt');
  fs.writeFileSync(tokenFile, token);

  const nodeBin = path.join(serverDir, 'node');
  const serverArgs = [];
  if (mode === 'after' && fs.existsSync(shimPath)) {
    serverArgs.push(`--require=${shimPath}`);
  }
  serverArgs.push(
    path.join(serverDir, 'out/server-main.js'),
    '--host=127.0.0.1',
    `--port=${port}`,
    `--connection-token-file=${tokenFile}`,
    `--server-data-dir=${serverDataDir}`,
    `--user-data-dir=${userDataDir}`,
    `--extensions-dir=${extDir}`,
    `--default-folder=${workspaceDir}`,
    '--accept-server-license-terms',
    '--disable-telemetry'
  );

  const serverProc = spawn(nodeBin, serverArgs, {
    env: {
      ...process.env,
      HOME: homeDir,
      TMPDIR: tmpDir,
      VSCODIUM_IPC_DIR: ipcDir,
      VSCODIUM_APP_WORKSPACE_DIR: workspaceDir,
      VSCODIUM_SERVER_PORT: String(port)
    },
    stdio: ['ignore', 'pipe', 'pipe']
  });

  const serverLogs = [];
  serverProc.stdout.on('data', (d) => serverLogs.push(d.toString()));
  serverProc.stderr.on('data', (d) => serverLogs.push(d.toString()));

  const selectedViewports = vpFilter
    ? VIEWPORTS.filter((v) => vpFilter.includes(v.name))
    : VIEWPORTS;
  if (selectedViewports.length === 0) {
    throw new Error(`No matching viewports for filter: ${JSON.stringify(vpFilter)}`);
  }

  const report = {
    mode,
    vscTag,
    port,
    webpEncoder: webpEncoder || 'png-fallback',
    documentedAllowRules: DOCUMENTED_ALLOW_RULES,
    scrollAllowList: SCROLL_ALLOW_LIST,
    surfaces: [],
    consoleErrors: [],
    summary: {
      totalSurfaces: 0,
      reachedSurfaces: 0,
      unreachedSurfaces: 0,
      overflowSurfaces: 0,
      totalOverflowIssues: 0,
      totalTruncations: 0,
      totalIgnored: 0,
      ignoredByRule: {
        'sr-offscreen': 0,
        'sash-hitarea': 0,
        'scroll-allowlist': 0
      }
    },
    baselineComparison: null
  };

  try {
    await waitForServerReady(port, serverLogs, 30000);
    const browser = await chromium.launch({ headless: true });

    for (const vp of selectedViewports) {
      const context = await browser.newContext({
        viewport: { width: vp.width, height: vp.height },
        deviceScaleFactor: vp.dsf,
        hasTouch: true,
        isMobile: true,
        colorScheme: 'dark'
      });
      const page = await context.newPage();
      page.on('console', (msg) => {
        if (msg.type() === 'error') {
          report.consoleErrors.push(`[${vp.name}] ${msg.text()}`);
        }
      });

      if (mode === 'after') {
        await page.addInitScript(({ cssText, jsText, assetHash }) => {
          if (window.top !== window) return;
          window.__vscodiumMobileUiHash = assetHash;
          function installCss() {
            var parent = document.head || document.documentElement;
            if (!parent || !cssText) return;
            var style = document.getElementById('vscodium-mobile-css');
            if (!style) {
              style = document.createElement('style');
              style.id = 'vscodium-mobile-css';
              style.textContent = cssText;
            }
            if (document.head && style.parentNode !== document.head) {
              document.head.appendChild(style);
            } else if (!style.parentNode) {
              parent.appendChild(style);
            }
          }
          installCss();
          document.addEventListener('DOMContentLoaded', installCss, { once: true });
          window.addEventListener('load', installCss, { once: true });
          if (jsText) {
            try { (0, eval)(jsText); } catch (e) { console.error('mobile-js eval failed', e); }
          }
        }, { cssText: mobileCss, jsText: mobileJs, assetHash: mobileUiHash });
      }

      const workbenchUrl = `http://127.0.0.1:${port}/?folder=${encodeURIComponent(workspaceDir)}&tkn=${token}`;
      await page.goto(workbenchUrl, { waitUntil: 'domcontentloaded' });
      await page.waitForSelector('.monaco-workbench', { timeout: 30000 });
      await page.waitForTimeout(2200);

      const saveVisualForViewport = ['p360', 'p390', 't600', 'l844'].includes(vp.name);

      const snap = async (surfaceName, actionFn) => {
        let actionError = null;
        if (actionFn) {
          try {
            await actionFn();
          } catch (err) {
            actionError = err;
            console.warn(`Surface action error [${vp.name}/${surfaceName}]: ${err.message}`);
          }
        }
        await page.waitForTimeout(450);

        const reachability = await checkSurfaceReached(page, surfaceName);
        const reached = !actionError && reachability.reached;
        const unreachedReason = actionError
          ? actionError.message.split('\n')[0]
          : reachability.reason;
        if (!reached) {
          console.error(`UNREACHED [${vp.name}/${surfaceName}]: ${unreachedReason}`);
        }

        const metrics = await measureOverflowAndTruncation(page, surfaceName);
        if (surfaceName === '11_extension_details') {
          const webviewFrames = page.frames().filter((f) => f.url().includes('/webview/'));
          let frameTextLen = 0;
          for (const f of webviewFrames) {
            try {
              frameTextLen += await f.evaluate(() => (document.body ? document.body.innerText.trim().length : 0));
            } catch {
              // ignore loading frames
            }
          }
          metrics.extensionReadmeLoaded = webviewFrames.length > 0 && frameTextLen > 0;
          metrics.extensionReadmeTextLen = frameTextLen;
        }
        let fileName = null;
        if (saveVisualForViewport) {
          const png = await page.screenshot({ type: 'png' });
          fileName = writeSnapshotImage(png, path.join(out, `${vp.name}_${surfaceName}`), webpEncoder);
        }
        report.surfaces.push({
          viewport: vp.name,
          width: vp.width,
          height: vp.height,
          surface: surfaceName,
          status: reached ? 'REACHED' : 'UNREACHED',
          unreachedReason: reached ? null : unreachedReason,
          file: fileName,
          ...metrics
        });
      };

      if (await page.locator('.monaco-workbench:not(.nosidebar)').count()) {
        await runCommandPalette(page, 'View: Close Primary Side Bar').catch(() => {});
      }
      await runCommandPalette(page, 'View: Close All Editors').catch(() => {});
      await snap('01_empty_editor', async () => {
        await page.waitForTimeout(300);
      });

      await snap('02_quick_open_palette', async () => {
        await openQuickInput(page, 2500);
      });
      await page.keyboard.press('Escape');

      await snap('03_explorer_sidebar', async () => {
        await runCommandPalette(page, 'View: Show Explorer');
      });

      await snap('04_editor_file_find', async () => {
        await runCommandPalette(page, 'View: Close Primary Side Bar').catch(() => {});
        await page.keyboard.press('Control+p');
        await page.waitForSelector('.quick-input-widget', { state: 'visible', timeout: 4000 });
        await page.waitForTimeout(150);
        await page.keyboard.type('src/index.ts', { delay: 12 });
        await page.waitForTimeout(450);
        await page.keyboard.press('Enter');
        await page.waitForTimeout(800);
        await page.keyboard.press('Control+f');
        await page.waitForSelector('.find-widget', { state: 'visible', timeout: 3000 }).catch(() => {});
      });
      await page.keyboard.press('Escape');

      await snap('05_extensions_sidebar', async () => {
        await runCommandPalette(page, 'View: Show Extensions');
        await page.waitForTimeout(600);
      });

      await snap('06_scm_diff_editor', async () => {
        await runCommandPalette(page, 'View: Close Primary Side Bar').catch(() => {});
        await runCommandPalette(page, 'View: Show Source Control');
        await page.waitForTimeout(450);
        const modRow = page.locator('.scm-view .monaco-list-row', { hasText: 'index.ts' }).first();
        if (await modRow.count()) {
          await modRow.click({ force: true });
          await page.waitForTimeout(650);
        }
        await runCommandPalette(page, 'View: Close Primary Side Bar').catch(() => {});
      });

      await snap('07_dialog_trust_modal', async () => {
        await runCommandPalette(page, 'View: Toggle Terminal');
        await page.waitForTimeout(500);
      });
      await trustWorkspaceIfDialogVisible(page);

      await snap('08_terminal_panel', async () => {
        if (!(await page.locator('.part.panel .terminal-wrapper').count())) {
          await runCommandPalette(page, 'View: Toggle Terminal');
        }
        await page.waitForTimeout(700);
      });
      await runCommandPalette(page, 'View: Close Panel').catch(() => {});

      await snap('09_settings_editor', async () => {
        if (await page.locator('.monaco-workbench:not(.nosidebar)').count()) {
          await runCommandPalette(page, 'View: Close Primary Side Bar').catch(() => {});
        }
        await runCommandPalette(page, 'Preferences: Open Settings (UI)');
        await page.waitForSelector('.settings-editor', { state: 'visible', timeout: 5000 });
        await page.waitForTimeout(400);
      });
      await runCommandPalette(page, 'View: Close Editor').catch(() => {});

      await snap('10_keybindings_editor', async () => {
        await openQuickInput(page, 2500);
        await page.waitForTimeout(150);
        await page.keyboard.type('Preferences: Open Keyboard Shortcuts', { delay: 10 });
        await page.waitForTimeout(450);
        const exactRow = page
          .locator('.quick-input-list-row', { hasText: 'Open Keyboard Shortcuts' })
          .filter({ hasNotText: 'JSON' })
          .filter({ hasNotText: 'Default' })
          .first();
        if (await exactRow.count()) await exactRow.click();
        else await page.keyboard.press('Enter');
        await page.waitForSelector('.keybindings-editor', { state: 'visible', timeout: 5000 });
      });
      await runCommandPalette(page, 'View: Close Editor').catch(() => {});

      await snap('11_extension_details', async () => {
        await runCommandPalette(page, 'Extensions: Show Built-in Extensions');
        await page.waitForTimeout(1000);
        const firstExt = page.locator('.extensions-viewlet .monaco-list-row').filter({ hasText: /./ }).nth(1);
        if (await firstExt.count()) {
          await firstExt.click({ force: true });
          await page.waitForTimeout(2000);
        }
        await runCommandPalette(page, 'View: Close Primary Side Bar').catch(() => {});
      });

      await snap('12_walkthrough_welcome', async () => {
        await openWalkthroughWelcome(page);
        await page.waitForTimeout(500);
      });

      await context.close();
    }

    await browser.close();
  } finally {
    serverProc.kill('SIGTERM');
    fs.rmSync(tempRoot, { recursive: true, force: true });
  }

  report.summary.totalSurfaces = report.surfaces.length;
  for (const s of report.surfaces) {
    if (s.status === 'UNREACHED') {
      report.summary.unreachedSurfaces += 1;
    } else {
      report.summary.reachedSurfaces += 1;
    }
    if (s.totalIssueCount > 0) {
      report.summary.overflowSurfaces += 1;
      report.summary.totalOverflowIssues += s.totalIssueCount;
    }
    report.summary.totalTruncations += s.truncationCount;
    report.summary.totalIgnored += s.ignoredCount || 0;
    for (const [ruleId, cnt] of Object.entries(s.ignoredByRule || {})) {
      report.summary.ignoredByRule[ruleId] = (report.summary.ignoredByRule[ruleId] || 0) + cnt;
    }
  }

  if (baselinePath && fs.existsSync(baselinePath)) {
    const baselineJson = JSON.parse(fs.readFileSync(baselinePath, 'utf8'));
    report.baselineComparison = compareReportWithBaseline(report, baselineJson);
  }

  if (writeBaselinePath) {
    const byViewportSurface = {};
    for (const s of report.surfaces) {
      if (!byViewportSurface[s.viewport]) byViewportSurface[s.viewport] = {};
      byViewportSurface[s.viewport][s.surface] = {
        status: s.status,
        totalIssueCount: s.totalIssueCount,
        truncationCount: s.truncationCount,
        ignoredCount: s.ignoredCount || 0
      };
    }
    fs.mkdirSync(path.dirname(writeBaselinePath), { recursive: true });
    fs.writeFileSync(
      writeBaselinePath,
      JSON.stringify(
        {
          schemaVersion: 1,
          sourceCommit: process.env.GITHUB_SHA || 'local',
          viewports: selectedViewports,
          beforeSummary: {
            totalSurfaces: report.summary.totalSurfaces,
            overflowSurfaces: report.summary.overflowSurfaces,
            totalOverflowIssues: report.summary.totalOverflowIssues,
            totalTruncations: report.summary.totalTruncations
          },
          byViewportSurface
        },
        null,
        2
      )
    );
  }

  fs.writeFileSync(path.join(out, 'report.json'), JSON.stringify(report, null, 2));
  console.log(formatCompactOffenderTable(report));

  if (!allowUnreached && report.summary.unreachedSurfaces > 0) {
    console.error(`HARNESS_FAIL: ${report.summary.unreachedSurfaces} surface(s) were UNREACHED!`);
    process.exit(1);
  }

  if (mode === 'after' && !allowOverflow && report.summary.overflowSurfaces > 0) {
    console.error(`HARNESS_FAIL: ${report.summary.overflowSurfaces} surface(s) have non-allow-listed horizontal overflow!`);
    process.exit(1);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
