# Execution Progress (Master Task: A -> B -> C)

Workspace note: No `.git` repository is initialized in `/app/applet` (GitHub push is managed outside the container). Milestones and verification commands are recorded here after each phase.

## Baseline
- **DONE**: Verified baseline build & tests (`FORCE_FETCH_SERVER=1 bash scripts/fetch-server.sh && gradle --no-daemon lintDebug testDebugUnitTest assembleDebug`) -> exit 0, 51 unit/Robolectric tests passing (`ExampleRobolectricTest`: 14, `ExampleUnitTest`: 3, `InstanceHubTest`: 17, `VSCodiumImprovementsTest`: 17), baseline APK = `181575921` bytes.

## Stream A — Instance Folder Handling (`DONE` — JVM/Node verified; device runtime `UNVERIFIED`)
- **Discovery (D1–D4)**:
  - **D1**: Spawn flags in `ServerProcess.kt:74-82` (`--default-folder` / `--default-workspace`); WebView URL built in `InstanceActivity.kt:124-156`; IPC open-folder in `FolderPickerIpc.kt` + `extensions/vscodium-open-folder/extension.js`.
  - **D2–D3**: Upstream `out/vs/code/browser/workbench/workbench.js` (`create`) prioritizes `?folder=`, `?workspace=`, `?ew=true` over server defaults/restored state, enabling R2 without server restart (`ServerService.kt`).
- **Implemented (R1–R6)**:
  - **R1**: `ActiveFolder(path, kind: FOLDER|WORKSPACE_FILE, updatedAt)` & `folderEpoch` (`InstanceConfig.kt`), `resolveOpenTarget`, `displayNextOpenPath`, legacy `currentFolder` migration.
  - **R2**: URL override (`InstanceActivity.kt:buildWorkbenchUrl`), no server restart on `startFolder` edits (`ServerService.kt`).
  - **R3–R4**: Atomic field-scoped `updateUserFields` & epoch-fenced `updateActiveFolder` (`InstanceStore.kt`).
  - **R5**: Dedicated `app/src/main/assets/extensions/vscodium-folder-tracker/{package.json,extension.js}` tracking `workspaceFile`/`workspaceFolders[0]`, ignoring `untitled:`, 500ms debounce, pinned `session-epoch.txt`.
  - **R6**: 1s flush/ack (`flush-folder.req`/`.ack`) on Leave & Stop (`InstanceActivity.kt:415-475`, `FolderPickerIpc.kt`), non-blocking read on `onStop()`.
  - **UI & Tests**: `HubActivity.kt`, `HubViewModel.kt`, `InstanceHubTest.kt` (`testStreamAR1*`, `testStreamAR2R3R4*`, `testStreamAR6*`), Node tracker tests.
- **Verification**: `vscodium-folder-tracker` JS tests passed; `gradle --no-daemon lintDebug testDebugUnitTest assembleDebug` BUILD SUCCESSFUL (51 unit/Robolectric tests passed); `scripts/verify-apk.sh` PASSED; APK = `182217582` bytes.

## Stream B — Native Terminal Environment (`DONE` — JVM/Node/APK verified; device runtime `UNVERIFIED`)
- **Tooling & ELF Staging**:
  - `tools-manifest.lock`: 26 pinned Termux `aarch64` `.deb` packages (T1: `bash`, `readline`, `libiconv`, `ncurses`, `busybox`, `libandroid-selinux`, `ripgrep`, `pcre2`, `libandroid-support`; T2: `git`, `less`, `curl`, `libcurl`, `libnghttp2`, `libnghttp3`, `libngtcp2`, `libssh2`, `openssl`, `zlib`, `ca-certificates`; T3: `openssh` clients, `ldns`, `libedit`, `krb5`, `libandroid-glob`, `libresolv-wrapper`).
  - `scripts/patch-elf-bionic.py` & `scripts/fetch-tools.sh`: staged 51 `.so` libs (`libt_*.so`, `librg.so`, `libcrypto3.so`, `libssl3.so`, `libz1.so`, etc.) with `PT_LOAD p_align >= 0x4000`, `DT_NEEDED` rewriting, `.rodata`/`.data` `com.termux` neutralization, and `assets/tools/tools-support.tar.gz` (`cert.pem`, `terminfo`, non-Perl `git-core`, seed rc/gitconfig files).
- **Device Crash Fix (OpenSSL `Exit code 20` / `ENOTDIR`)**:
  - **Root cause**: `scripts/patch-elf-bionic.py:91` previously rewrote `/data/data/com.termux` to `/dev/null/tmx_disable`; because `/dev/null` is a character device, `libcrypto3.so` `BIO_new_file("/dev/null/tmx_disable/files/usr/etc/tls/openssl.cnf", "rb")` returned `ENOTDIR` (`Not a directory`) rather than `ENOENT`, causing `libnode.so` OpenSSL initialization to abort with exit code 20. Additionally, `scripts/fetch-server.sh:255` lacked `--neutralize-termux` when invoked standalone.
  - **Fix**: Switched `NEUTRAL_PREFIX_BYTES` to `/system/etc/tmx_disab` (`scripts/patch-elf-bionic.py:90-93,363-373,501-505` — non-existent subpath under `0755` `/system/etc` cleanly yields `ENOENT`), enforced rejection of `/dev/null/tmx_disable` in ELF verification, added `--neutralize-termux` / `--strict-termux-strings` to `scripts/fetch-server.sh:250,256,303`, set `env["OPENSSL_CONF"] = "/dev/null"` in `ServerProcess.kt:150,564` + `preload-platform-shim.js:218` + `InstanceConfig.kt:130`, and fixed `SIGPIPE` in `scripts/verify-apk.sh:102`.
- **Verification**: `SHIM_STREAM_B_PASS`; `patch-elf-bionic.py --patch --neutralize-termux --verify --strict-termux-strings` patched 28 `.so` files (0 `/dev/null/tmx_disable`, 0 unneutralized `com.termux`); `gradle --no-daemon lintDebug testDebugUnitTest assembleDebug` `BUILD SUCCESSFUL` (55/55 unit/Robolectric tests passing); `scripts/verify-apk.sh` PASSED (52 APK libs, 16KB `p_align`, `zipalign -c 4`, `tools-support` clean); final APK = `192684566` bytes (`+11,108,645 B` vs Baseline `181575921` B).

## Stream C — Complete Mobile Redesign & Native Alignment (`DONE` — Chromium/JVM verified; on-device `UNVERIFIED`)
- **Phase 0 (`DONE`)**: `UI_COVERAGE.md` (`36` rows: `DONE: 36`, `BLOCKED: 0`, `TODO: 0`). Captured root causes for S1–S4, K1–K3, and virtualized list JS height scaling (`workbench.sideBar.experimental.fontSize` via `t4t()`).
- **Phase 1 (`DONE`)**: Playwright harness (`scripts/playwright-harness/`, `verify-single-source.mjs`, CI `mobile-snapshots` job in `.github/workflows/android.yml:183-243`). Baseline `--mode=before` (24 snapshots) reproduced K1 overflows (`portrait/08_dialog_trust_modal`, `portrait/10_settings_editor_k1`, `portrait/11_keybindings_editor`).
- **Phase 2 (`DONE`)**: `DESIGN.md` tokens (`DarkHubColors`/`LightHubColors` palette, spacing, radii), bundled `VSCodium Mobile Dark` & `VSCodium Mobile Light` theme extension (`app/src/main/assets/extensions/vscodium-mobile-themes/`), and Layer 1 `mobile-defaults.json` (`workbench.editor.useModal: "off"`, `workbench.activityBar.location: "top"`, `workbench.sideBar.experimental.fontSize: 15`, `chat.disableAIFeatures: true`, etc.).
- **Phase 3 (`DONE`)**: Layer 3 `workbench-mobile.css` (zero `MutationObserver`), Layer 3 `workbench-mobile.js`, Layer 2/Shim `preload-platform-shim.js` (`webviewEndpoint` `http://{{uuid}}.localhost:<port>/...` + CSP `frame-src http://*.localhost:*`), and `WebViewCrashGuard.kt` loopback host allowlist (`*.localhost`). `--mode=after`: 25 snapshots (`0` overflow/layout issues in `report.json`; K2 README loaded 275 chars; `ExtensionEditor` title wraps cleanly); total snapshot size = `9755475` B files (`9766912` B `du -sh -B1` <= 60 MB).
- **Phase 4 (`DONE`)**:
  - `TouchAccessoryBar.kt:22-375`: single-row horizontally scrollable 48dp grouped bar (`Ctrl`/`Alt`/`Shift`/`Esc`/`Tab` with sticky tap `·` & double-tap lock `•`, arrows with 400ms/60ms key repeat, `Home`/`End`/`PgUp`/`PgDn`, all 23 bash symbols including `*` and `:`) using `DarkHubColors`/`LightHubColors`.
  - `WebKeyInjector.kt:20-385`: `.native-edit-context` (`el.editContext`) `TextUpdateEvent` + `.xterm-helper-textarea` `InputEvent` dispatch + `focusin`/`focusout` `onEditableFocusChanged` bridge (live Playwright verified against `1.143.17232`: EditContext 23-symbol exact match + live terminal `echo` & sticky `Ctrl+C` interrupt).
  - `InstanceActivity.kt:232,273,547,576`, `HubActivity.kt:848-849` (`exclude(WindowInsets.ime)`), `WorkbenchHtmlRenderer.kt:27-108` (`prefers-reduced-motion: reduce`), `ThemeColorHelper.kt:40-51`, `WebViewConfigurator.kt:268`.
- **Phase 5 (`DONE`)**: `verify-single-source.mjs` (`SINGLE_SOURCE_SYNC_OK`), `verify-ci-guards.mjs` (`CI_GUARDS_PASS`: 29 settings, 147 CSS classes), `gradle --no-daemon lintDebug testDebugUnitTest assembleDebug` (`BUILD SUCCESSFUL`, 55/55 unit/Robolectric tests passing), `scripts/verify-apk.sh` (`All APK verifications PASSED`).

## Post-Streams (`DONE`)
- Updated `README.md` (`NullTrace` branding; end-user sections preserved; removed `Developer & Build Reference` onward).

## Open Decisions (Decision Gate — Report Only, <= 20 lines)
- **Layer 5 status**: Not implemented in automated CI builds (`scripts/fetch-server.sh` uses prebuilt upstream VSCodium `1.143.17232`). Virtualized list row heights scale cleanly via `workbench.sideBar.experimental.fontSize` (`15`), K1 resolved via `workbench.editor.useModal: "off"`, and K2 resolved via `preload-platform-shim.js` `webviewEndpoint` + CSP. Only low-priority desktop modals inside native-dialog paths or custom virtualized icon-padding would benefit from a Layer 5 `vscode` fork rebuild (heavy CI maintenance cost).

## Device Runtime `UNVERIFIED`
- Physical ARM64 device/Android System WebView execution of `libnode.so` (post OpenSSL `/system/etc/tmx_disab` + `OPENSSL_CONF=/dev/null` fix), `libt_*` terminal binaries, K2 `*.localhost` iframe rendering inside Android WebView, soft IME `imePadding()`, and physical QWERTY keyboard suppression on `InstanceActivity`.

## Follow-Up Part 5 Redesign (After Workspace Restore + Repo Move)
- **Step 0 (`DONE`)**: Verified restored directories (`app/`, `scripts/`, `.github/workflows/`, `server-manifest.lock`, `PROGRESS.md`, `UI_COVERAGE.md`, `DESIGN.md`, `.gitignore`). `NO_GIT`. Checked 10 largest repo files (all `< 230 KB`, largest `cacert.pem` `222073` B; generated dirs properly ignored). Zero `ItsMebun`/repo-URL hits; `scripts/fetch-server.sh:39-52` falls back cleanly to official `VSCodium/vscodium` release. `gradle --no-daemon assembleDebug` failed only on restored `InstanceBackPolicy.kt` missing `isSidebarDrawerOpen`/`CLOSE_SIDEBAR_DRAWER` expected by `InstanceActivity.kt:368,379` (and `ServerInstaller.kt`/`mobile-defaults.json`/`preload-platform-shim.js` pre-date `VSCodiumImprovementsTest.kt:1058-1081`).
- **Step 1 (`DONE`)**: Removed `upload-artifact` from `android.yml` (`build-apk` -> prerelease `latest-debug`; `mobile-snapshots` -> `dist-snapshots/mobile-workbench-snapshots.zip` `<= 10 MB` on prerelease `latest-snapshots`), both `continue-on-error: true` with `permissions: contents: write`. Added `paths-ignore: ['**.md', 'docs/**']`, `check-snapshot-paths` gating `mobile-snapshots` on `workflow_dispatch` or `push` touching `app/src/main/assets/shim/**` / `scripts/playwright-harness/**`, explicit `timeout-minutes` (`25`/`5`/`20`), and quota notice in `README.md`.
- **Phase 1: Sidebar (E2, E3) (`DONE`)**:
  - E2 Handle position root cause: `workbench-mobile.css:771` selector `.monaco-split-view2.horizontal > .split-view-container > .split-view-view:has(> .part.sidebar)` failed to match grid layout hierarchy on device, leaving `.part.sidebar` at desktop engine default 170px (~43% width), while CSS line 862 hardcoded handle to `calc(min(85vw, 380px) - 12px) !important`. Fixed by directly styling `.monaco-workbench:not(.nosidebar) .part.sidebar` to `position: fixed !important; width: min(85vw, 380px) !important; min-width: min(85vw, 380px) !important;`.
  - Handle measurement: Measures real element via `sidebar.getBoundingClientRect().right` on every frame and via `ResizeObserver`. 24px touch target, 4x32px rounded grip (`--vscode-scrollbarSlider-hoverBackground`), centered vertically at 50%, flush with left edge when closed (`left: 0`).
  - Behavior: Gesture drag uses CSS `transform: translate3d(...)` (zero layout thrash), snaps open/closed based on position (35% threshold) and velocity (`|vx| > 0.3`). Tap on handle toggles. Left-edge swipe opens. Dragging handle back closes. Android Back closes drawer before exit prompt.
  - E3 Scrim: completely removed dark overlay/scrim everywhere. Dead scrim code removed.
  - Sidebar touch isolation: touches inside `.part.sidebar` (tabs, tree, buttons, scrolling) never close drawer. No tap-outside-to-close.
  - Verification: `verify-ci-guards.mjs` (CI_GUARDS_PASS), `verify-single-source.mjs` (SINGLE_SOURCE_SYNC_OK), `compile_applet` (BUILD SUCCESSFUL), `testDebugUnitTest` (56/56 tests passing), `verify-apk.sh` (PASSED).

