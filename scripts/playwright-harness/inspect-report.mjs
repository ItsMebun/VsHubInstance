import { chromium } from 'playwright';
import fs from 'node:fs';

const r = JSON.parse(fs.readFileSync('snapshots/inspect/report.json', 'utf8'));
console.log('Surfaces:', r.surfaces.map(s => `${s.surface}: issues=${s.totalIssueCount}, trunc=${s.truncationCount}`).join('\n'));
