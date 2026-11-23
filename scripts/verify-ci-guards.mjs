import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');

function resolveServerRoot() {
  if (process.env.VSCODIUM_SERVER_DIR) {
    return path.resolve(process.env.VSCODIUM_SERVER_DIR);
  }
  const lock = JSON.parse(fs.readFileSync(path.join(repoRoot, 'server-manifest.lock'), 'utf8'));
  const vscTag = lock.vscodium_tag;
  const serverDir = path.join(repoRoot, '.cache', 'server-x64', vscTag);
  const workbenchJs = path.join(serverDir, 'out', 'vs', 'code', 'browser', 'workbench', 'workbench.js');
  if (fs.existsSync(workbenchJs)) {
    return serverDir;
  }
  const tarCandidates = [
    path.join(repoRoot, '.cache', 'server-download', lock.asset_name || ''),
    path.join(repoRoot, '.cache', 'server-download', `vscodium-reh-web-linux-x64-${vscTag}.tar.gz`),
    path.join(repoRoot, '.cache', 'server-download', `vscodium-reh-web-linux-arm64-${vscTag}.tar.gz`)
  ];
  for (const tarPath of tarCandidates) {
    if (tarPath && fs.existsSync(tarPath)) {
      fs.mkdirSync(serverDir, { recursive: true });
      execFileSync('tar', ['-xzf', tarPath, '--strip-components=1', '-C', serverDir], { stdio: 'inherit' });
      return serverDir;
    }
  }
  throw new Error(`Missing unpacked VSCodium tree at ${serverDir} and tarball at ${tarCandidates[0]}`);
}

function stripCssComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

function stripJsComments(js) {
  return js
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/\/\/[^\n]*/g, '');
}

function extractCssSelectors(cleanCss) {
  const selectors = [];
  let depth = 0;
  let current = '';
  for (let i = 0; i < cleanCss.length; i++) {
    const ch = cleanCss[i];
    if (ch === '{') {
      const header = current.trim();
      if (header && !header.startsWith('@')) {
        selectors.push(header);
      }
      depth++;
      current = '';
    } else if (ch === '}') {
      depth = Math.max(0, depth - 1);
      current = '';
    } else {
      current += ch;
    }
  }
  return selectors;
}

function main() {
  const errors = [];
  const serverRoot = resolveServerRoot();
  const workbenchJsPath = path.join(serverRoot, 'out', 'vs', 'code', 'browser', 'workbench', 'workbench.js');
  const workbenchCssPath = path.join(serverRoot, 'out', 'vs', 'code', 'browser', 'workbench', 'workbench.css');

  if (!fs.existsSync(workbenchJsPath) || !fs.existsSync(workbenchCssPath)) {
    throw new Error(`Missing workbench.js or workbench.css under ${serverRoot}`);
  }

  const workbenchJs = fs.readFileSync(workbenchJsPath, 'utf8');
  const workbenchCss = fs.readFileSync(workbenchCssPath, 'utf8');

  const defaultsPath = path.join(repoRoot, 'app/src/main/assets/shim/mobile-defaults.json');
  const mobileDefaults = JSON.parse(fs.readFileSync(defaultsPath, 'utf8'));
  const settingKeys = Object.keys(mobileDefaults);
  for (const key of settingKeys) {
    if (!workbenchJs.includes(key)) {
      errors.push(`Setting key "${key}" in mobile-defaults.json was not found in served workbench.js`);
    }
  }

  const mobileCssPath = path.join(repoRoot, 'app/src/main/assets/shim/workbench-mobile.css');
  const rawCss = fs.readFileSync(mobileCssPath, 'utf8');
  const cleanCss = stripCssComments(rawCss);
  const selectorHeaders = extractCssSelectors(cleanCss);

  const classNames = new Set();
  for (const header of selectorHeaders) {
    for (const m of header.matchAll(/\.([a-zA-Z_-][a-zA-Z0-9_-]*)/g)) {
      classNames.add(m[1]);
    }
    if (/(^|[\s,+>~:(])\*(?=[\s,+>~:).{\[]|$)/.test(header)) {
      errors.push(`Forbidden universal selector "*" found in CSS rule: "${header.slice(0, 80)}"`);
    }
  }

  for (const cls of classNames) {
    if (!workbenchCss.includes(`.${cls}`) && !workbenchJs.includes(cls)) {
      errors.push(`CSS class ".${cls}" in workbench-mobile.css was not found in served workbench.css or workbench.js`);
    }
  }

  if (/backdrop-filter\s*:/i.test(cleanCss)) {
    errors.push('Forbidden "backdrop-filter" found in workbench-mobile.css');
  }
  for (const m of cleanCss.matchAll(/box-shadow\s*:\s*([^;}{]+)[;}]/gi)) {
    const val = m[1].replace(/!important/gi, '').trim().toLowerCase();
    if (val !== 'none') {
      errors.push(`Forbidden non-none box-shadow "${m[1].trim()}" found in workbench-mobile.css`);
    }
  }

  const ruleBlocks = cleanCss.matchAll(/([^{}]+)\{([^{}]*)\}/g);
  for (const m of ruleBlocks) {
    const sel = m[1].trim();
    const body = m[2];
    if (sel.includes('.monaco-list-row') && /(min-height|(?<![a-z-])height)\s*:\s*auto\b/i.test(body)) {
      errors.push(`Forbidden virtualized .monaco-list-row auto-height override in selector: "${sel}"`);
    }
  }

  const mobileJsPath = path.join(repoRoot, 'app/src/main/assets/shim/workbench-mobile.js');
  const cleanMobileJs = stripJsComments(fs.readFileSync(mobileJsPath, 'utf8'));
  for (const forbidden of ['MutationObserver', 'requestAnimationFrame', 'setInterval']) {
    if (cleanMobileJs.includes(forbidden)) {
      errors.push(`Forbidden pattern "${forbidden}" found in workbench-mobile.js`);
    }
  }

  const nativeUiFiles = [
    'app/src/main/java/com/example/HubTheme.kt',
    'app/src/main/java/com/example/TouchAccessoryBar.kt',
    'app/src/main/java/com/example/WorkbenchHtmlRenderer.kt',
    'app/src/main/java/com/example/ThemeColorHelper.kt',
    'app/src/main/java/com/example/InstanceActivity.kt',
    'app/src/main/java/com/example/HubActivity.kt',
    'app/src/main/java/com/example/WebViewConfigurator.kt'
  ];
  for (const rel of nativeUiFiles) {
    const src = fs.readFileSync(path.join(repoRoot, rel), 'utf8');
    for (const legacyHex of ['#181A1F', '#21252B', '#0078D4']) {
      if (src.toUpperCase().includes(legacyHex)) {
        errors.push(`Legacy hardcoded color "${legacyHex}" found in ${rel}; use HubTokens`);
      }
    }
  }

  if (errors.length > 0) {
    console.error(`CI_GUARDS_FAILED (${errors.length} violation(s)):`);
    for (const err of errors) {
      console.error(`  - ${err}`);
    }
    process.exit(1);
  }

  console.log(
    `CI_GUARDS_PASS: verified ${settingKeys.length} settings, ${classNames.size} CSS classes, and all CSS/JS/Native design guards against VSCodium tree.`
  );
}

main();
