import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '../..');

const requiredAssets = [
  'app/src/main/assets/shim/workbench-mobile.css',
  'app/src/main/assets/shim/workbench-mobile.js',
  'app/src/main/assets/shim/mobile-defaults.json',
  'app/src/main/assets/shim/preload-platform-shim.js',
  'app/src/main/assets/extensions/vscodium-mobile-themes/package.json',
  'app/src/main/assets/extensions/vscodium-mobile-themes/themes/vscodium-mobile-dark.json',
  'app/src/main/assets/extensions/vscodium-mobile-themes/themes/vscodium-mobile-light.json'
];

const kotlinChecks = [
  {
    file: 'app/src/main/java/com/example/WebViewConfigurator.kt',
    mustContain: ['shim/workbench-mobile.css', 'shim/workbench-mobile.js']
  },
  {
    file: 'app/src/main/java/com/example/ServerInstaller.kt',
    mustContain: ['shim/mobile-defaults.json', 'installBuiltinExtensionsFromAssets']
  }
];

let failed = false;

for (const rel of requiredAssets) {
  const full = path.join(repoRoot, rel);
  if (!fs.existsSync(full)) {
    console.error(`MISSING single-source asset: ${rel}`);
    failed = true;
  }
}

for (const check of kotlinChecks) {
  const full = path.join(repoRoot, check.file);
  const content = fs.readFileSync(full, 'utf8');
  for (const needle of check.mustContain) {
    if (!content.includes(needle)) {
      console.error(`DIVERGENCE: ${check.file} does not reference "${needle}"`);
      failed = true;
    }
  }
}

// Fail if duplicate copies exist inside scripts/playwright-harness
for (const entry of fs.readdirSync(__dirname)) {
  if (entry.endsWith('.css') || entry === 'mobile-defaults.json' || entry === 'themes') {
    console.error(`DIVERGENCE: Duplicate asset found in harness directory: ${entry}`);
    failed = true;
  }
}

if (failed) {
  process.exit(1);
}
console.log('SINGLE_SOURCE_SYNC_OK: Playwright harness and Android app share identical asset paths.');
