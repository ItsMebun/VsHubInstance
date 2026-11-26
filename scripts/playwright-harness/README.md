# VSCodium Mobile Snapshot Harness

Captures mobile viewport screenshots of the VSCodium web workbench (`vscodium-reh-web-linux-x64-1.143.17232`) across portrait (`360x800`, `390x844`, `412x915`, `600x960`) and landscape (`844x390`, `915x412`) with touch enabled.

> **Important limitation**: Desktop Playwright Chromium only approximates Android System WebView. IME soft-keyboard resizing, Android `WindowInsets`, hardware keyboard suppression, `TouchAccessoryBar`, native Compose dialogs, and WebView Multi-Profile behavior **must still be verified on a real Android device** (see `UI_COVERAGE.md` / `PROGRESS.md` device checklists).

## Single Source of Truth

This harness loads the exact same files that the Android app ships under `app/src/main/assets/`:

- `app/src/main/assets/shim/workbench-mobile.css`
- `app/src/main/assets/shim/workbench-mobile.js`
- `app/src/main/assets/shim/mobile-defaults.json`
- `app/src/main/assets/shim/preload-platform-shim.js`
- `app/src/main/assets/extensions/vscodium-mobile-themes/`

Run `npm run verify-sync` to verify that `WebViewConfigurator.kt` and `ServerInstaller.kt` reference these exact asset paths and no duplicate copies exist.

## Documented Allow-List Rules (`harness-rules.mjs`)

To keep pass/fail strictly focused on real layout bugs while keeping every ignored element auditable:

1. **`sr-offscreen`**: Screen-reader-only / offscreen-by-design elements (`position: absolute|fixed` with `left`/`right` beyond `±1000px`, visually-hidden `clip`/`clip-path` rects, or `aria-live` live regions — including `.monaco-aria-container`, `.monaco-alert`, `.quick-input-visible-count` and nested `.monaco-count-badge`).
2. **`sash-hitarea`**: Invisible VS Code split/corner sash hit areas (`.orthogonal-drag-handle`, `.monaco-sash`) that contain no text, no media/interactive child, and have transparent background.
3. **`scroll-allowlist`**: Documented horizontal scroll containers (`SCROLL_ALLOW_LIST`).

All allow-listed hits are tallied separately as `ignored` (`[sr=..., sash=..., scroll=...]`) per surface and in `report.json`. Any surface that fails to reach its target selector is flagged `UNREACHED` (never silently passing).

## Usage

```bash
# Verify single-source synchronization & rule unit tests
npm run verify-sync
npm run test-rules

# Routine check (390x844 + 844x390 against committed baseline-counts.json)
node capture-snapshots.mjs --mode=after --out=snapshots/after --viewports=390x844,844x390 --baseline=baseline-counts.json

# Full 6-viewport matrix + optional before capture
node capture-snapshots.mjs --mode=before --out=snapshots/before --allow-overflow --write-baseline=snapshots/before-baseline.json
node capture-snapshots.mjs --mode=after --out=snapshots/after --baseline=snapshots/before-baseline.json
```
