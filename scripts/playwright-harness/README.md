# VSCodium Mobile Snapshot Harness

Captures mobile viewport screenshots of the VSCodium web workbench (`vscodium-reh-web-linux-x64-1.143.17232`) across portrait (`390x844`, `deviceScaleFactor: 3`, touch enabled) and landscape (`844x390`, `deviceScaleFactor: 3`, touch enabled).

> **Important limitation**: Desktop Playwright Chromium only approximates Android System WebView. IME soft-keyboard resizing, Android `WindowInsets`, hardware keyboard suppression, `TouchAccessoryBar`, native Compose dialogs, and WebView Multi-Profile behavior **must still be verified on a real Android device** (see `UI_COVERAGE.md` / `PROGRESS.md` device checklists).

## Single Source of Truth

This harness loads the exact same files that the Android app ships under `app/src/main/assets/`:

- `app/src/main/assets/shim/workbench-mobile.css`
- `app/src/main/assets/shim/workbench-mobile.js`
- `app/src/main/assets/shim/mobile-defaults.json`
- `app/src/main/assets/shim/preload-platform-shim.js`
- `app/src/main/assets/extensions/vscodium-mobile-themes/`

Run `npm run verify-sync` to verify that `WebViewConfigurator.kt` and `ServerInstaller.kt` reference these exact asset paths and no duplicate copies exist.

## Usage

```bash
# Verify single-source synchronization
npm run verify-sync

# Capture snapshots (after Phase 2/3 assets exist; --mode=before captures upstream baseline)
node capture-snapshots.mjs --mode=before --out=snapshots/before
node capture-snapshots.mjs --mode=after --out=snapshots/after
```
