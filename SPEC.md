# VSCodium Android Architecture & Optimization Specification

- **Target Project**: VSCodium Android (`arm64-v8a`, `applicationId`: `com.example.vscodium`, `compileSdk = 36`, `targetSdk = 34`, `minSdk = 29`)
- **Reference Project**: VSCodroid (`https://github.com/rmyndharis/VSCodroid.git`, MIT License)
- **Reference Commit SHA**: `5c3baf5b1133a5b0c3a72d27e41457219e338065`
- **Verification Environment Status**: All Android device / emulator runtime behavior is **`UNVERIFIED`** (no Android Emulator or `adb` is present in this environment). Host build, lint, APK ELF checks, and Robolectric JVM unit tests are executed locally.

---

## 1. Reference Repository Inventory & Read-Depth Log

Reference inventory derived from `git ls-files` (890 tracked files at commit `5c3baf5b1133a5b0c3a72d27e41457219e338065`).

| Group / Path | Count | Read Depth | Notes / Key Files Examined |
| --- | ---: | --- | --- |
| Root metadata (`README.md`, `NOTICE.md`, `VSCODE_VERSION`, `VSCODE_COMMIT`) | 4 | `FULL` | `VSCODE_VERSION` (`1.139.1`), `VSCODE_COMMIT`, `NOTICE.md`, `README.md` |
| `android/app/src/main/kotlin/com/vscodroid/` core & service | 5 | `FULL` / `SKIM` | `MainActivity.kt` (`FULL` ~1–160, 270–810, 951–3300), `SplashActivity.kt` (`FULL` 1–850, 1000–1280), `service/NodeService.kt` (`FULL` 150–1700), `service/ProcessManager.kt` (`SKIM` key lifecycle/backoff sections), `service/EditorGateway.kt` (`FULL` 138–316) |
| `android/app/src/main/kotlin/com/vscodroid/keyboard/` | 6 | `FULL` | `ExtraKeyRow.kt`, `ExtraKeyButton.kt`, `KeyInjector.kt`, `KeyMapping.kt`, `GestureTrackpad.kt`, `KeyboardDismissal.kt` |
| `android/app/src/main/kotlin/com/vscodroid/webview/` | 3 | `FULL` / `SKIM` | `VSCodroidWebView.kt` (`FULL`), `VSCodroidWebChromeClient.kt` (`FULL`), `VSCodroidWebViewClient.kt` (`SKIM` error/render-gone/proxy/SW sections) |
| `android/app/src/main/kotlin/com/vscodroid/bridge/` & `util/` | 8 | `FULL` / `SKIM` | `SecurityManager.kt` (`FULL`), `WebViewVersion.kt` (`FULL`), `ViewInsets.kt` (`FULL`), `ClipboardBridge.kt` (`FULL`), `AndroidBridge.kt` (`SKIM`), `Environment.kt` (`SKIM` 1–450), `StorageManager.kt` (`SKIM`) |
| `android/app/src/main/assets/` (`dns-proxy.js`, `server.js`, `platform-fix.js`, `process-monitor.js`) | 4 | `FULL` / `SKIM` | All four runtime JS shims inspected for platform spoofing, DNS caching, phantom budget monitoring, and theme detection |
| `android/app/src/main/AndroidManifest.xml` & `android/app/build.gradle.kts` | 2 | `FULL` / `SKIM` | Permissions, `configChanges`, `targetSdk`, asset sizing, `bundleNotices` |
| `patches/` (`0001`..`0045`) | 45 | `SKIM` | Read headers/purposes of all 45 VS Code source patches; read `0009` (`ptyhost` worker) in full |
| `docs/` (`PLAY_EDGE_TO_EDGE.md`, `06-SECURITY.md`, `DEVICE_TEST_CHECKLIST.md`, etc.) | ~10 | `SKIM` | `PLAY_EDGE_TO_EDGE.md` (`FULL`), `06-SECURITY.md`, `DEVICE_TEST_CHECKLIST.md` |
| `scripts/` (`build-native-addons.sh`, etc.) | ~25 | `SKIM` | Read `build-native-addons.sh` (1–120); others `UNREAD` |
| Remaining `android/` tests, `res/`, `branding/`, `docker/`, `.github/`, `licenses/` | ~778 | `UNREAD` / `SKIM` | Cataloged via `git ls-files`; untouched where irrelevant to clean-room Android/runtime architecture |

---

## 2. Target Workspace Baseline & Critical Finding (Shipped Tarball vs Build Scripts)

1. **Application Files**:
   - `app/build.gradle.kts`: `compileSdk = 36`, `targetSdk = 34`, `minSdk = 29`, `arm64-v8a` only, `useLegacyPackaging = true`, `noCompress += ["zst", "gz", "tgz"]`.
   - `app/src/main/java/com/example/`: `MainActivity.kt` (695L), `WebViewConfigurator.kt` (332L), `ServerService.kt` (201L), `ServerProcess.kt` (363L), `ServerInstaller.kt` (512L), `FolderPickerIpc.kt` (150L), `StoragePathResolver.kt` (91L), `ClipboardBridge.kt` (92L).
   - `app/src/main/assets/`: `shim/preload-platform-shim.js`, `certs/cacert.pem`, `extensions/vscodium-open-folder/{package.json,extension.js}`, `server/vscodium-reh-web-linux-arm64-1.143.17232.tar.gz`, `server/server-manifest.json`.
   - `app/src/test/java/com/example/ExampleRobolectricTest.kt` (379L, 18 Robolectric tests).
2. **Important Discrepancy Found in Staged Server Archive (`server-manifest.lock` + `scripts/fetch-server.sh:34-58, 71-76`)**:
   - Although `scripts/build-server.sh` and `android-patches/{001..003}` exist in the repo, the currently staged `vscodium-reh-web-linux-arm64-1.143.17232.tar.gz` (4,709 entries, 100.3 MB) is an **unpatched upstream VSCodium `reh-web` release** (`e646868227c3e3a9e3f24277c8c7220be42c0be7`).
   - Direct inspection of the tarball confirms:
     - All bundled `.node` binaries (`node-pty/build/Release/pty.node`, `@parcel/watcher`, `@vscode/spdlog`, `@vscode/deviceid`, `@vscode/sqlite3`, `kerberos`, `native-watchdog`) are **glibc ELFs** linking `ld-linux-aarch64.so.1` and `libc.so.6`, which Android Bionic cannot `dlopen()`.
     - Android patches (`001-ptyhost-as-worker-thread.patch`, `002-webview-disable-service-worker.patch`, `003-fit-horizontal-panels-to-narrow-viewports.patch`) are **not** compiled into the currently staged `out/server-main.js` or `out/vs/code/browser/workbench/workbench.js`.
     - Only `libnode.so` (Termux `nodejs-lts` `v24.22.3`, `patchelf`-relinked against Termux shared libraries in `jniLibs/arm64-v8a/`) and `librg.so` (`ripgrep` + `libpcre2-8.so`, symlinked by `ServerInstaller.ensureRipgrepSymlinks` at lines 379–401) are Bionic-native today.
   - Because rebuilding the full VS Code `reh-web` tree via `scripts/build-server.sh` takes ~1–2 hours with NDK + Gulp (`NODE_OPTIONS=--max-old-space-size=8192`) and produces a 100 MB release artifact, **rebuild tasks are separated into the `defer` backlog**, while runtime JS/CSS workarounds, `NODE_EXTRA_CA_CERTS` wiring, touch/insets UI, retry logic, and smart DNS/HTTP improvements are implemented **now**.

---

## 3. Architecture & Process Model

### Reference (`VSCodroid`)
- **Activities**: `SplashActivity` (`SplashActivity.kt:48`) handles first-run asset unpacking, optional toolchain packs, and transition to `MainActivity` (`MainActivity.kt:126`), both inside the app's ART UI process (~4–9 MB ART heap, `AndroidManifest.xml:28-35`).
- **Foreground Service**: `NodeService` (`service/NodeService.kt:75`) with `foregroundServiceType="specialUse"` (`AndroidManifest.xml:189-195`) spawns `ProcessManager` (`service/ProcessManager.kt:44`), which execs Bionic `libnode.so` from `nativeLibraryDir`.
- **WebView**: Single full-screen WebView running in Chromium's sandboxed renderer process (`com.vscodroid...sandboxed_process0`). Communicates only over loopback `127.0.0.1:<port>` with a `vscodroid-secret` or query connection token + origin-pinned JS bridge (`AndroidBridge`, `ClipboardBridge`).
- **Bootstrap wrapper**: Spawns `assets/server.js` (HTTP proxy / CDN resource interceptor / workbench shell bootstrap + `process-monitor.js` + `dns-proxy.js` / `platform-fix.js`), plus `patches/0009` converting PtyHost to `worker_threads` to preserve Android 12+ 32-phantom-process budget.

### Ours (`VSCodium`)
- **Single Activity**: `MainActivity` (`MainActivity.kt:59`) immediately creates an `EditorWebView` (`MainActivity.kt:43-51`, setting `IME_FLAG_NO_EXTRACT_UI | IME_FLAG_NO_FULLSCREEN`), shows an HTML loading placeholder (`MainActivity.kt:349-406`), and binds to `ServerService` (`ServerService.kt:25`).
- **Foreground Service**: `ServerService` (`ServerService.kt:113-125`) runs `ServerInstaller.ensureInstalled()` (`ServerInstaller.kt:65`) on `Dispatchers.IO`, then launches `ServerProcess` (`ServerProcess.kt:21`).
- **Node Child Process**: `ServerProcess` executes `nativeLibraryDir/libnode.so` running `out/server-main.js` directly with `--host=127.0.0.1 --port=<ephemeral> --connection-token-file=...` (`ServerProcess.kt:181-192`) and `NODE_OPTIONS="--require=<filesDir>/preload-platform-shim.js --max-old-space-size=<256..768>"` (`ServerProcess.kt:211`).
- **Key Architectural Gaps**:
  - `ServerInstaller.kt:92` extracts `cacert.pem` to `filesDir/cacert.pem`, **but `ServerProcess.kt:199-212` never sets `NODE_EXTRA_CA_CERTS`**, leaving Node using only OpenSSL compile-time defaults.
  - No `worker_threads` wrapper at runtime for child forks in the unpatched tarball, though Node's `--require` preload can hook telemetry/networking and cleanly optimize DNS/HTTP without breaking upstream modules.

---

## 4. Startup Sequence, Timeouts & Failure Paths

### Reference (`VSCodroid`)
1. `SplashActivity.onCreate` paints window with `lastPageColor` (`SplashActivity.kt:100-106`), holds process via `NodeService`, unpacks `vscode-reh` + `usr` + `extensions` under mutex (`SplashActivity.kt:365+`), checks disk (`LOW_STORAGE_BYTES = 100MB`, `StorageManager.kt:274`).
2. `MainActivity` checks WebView version (`WebViewVersion.MINIMUM_CHROME_MAJOR = 125`, `WebViewVersion.kt:35`), drops stale HTTP cache once per build (`dropCacheLeftByEarlierBuild`), binds `NodeService`.
3. `ProcessManager` spawns Node, waits with bounded exponential probes until readiness, syncs `lastPageColor` via `WebMessageCompat` + `WebViewCompat.postVisualStateCallback`, and reveals the WebView once painted.

### Ours (`VSCodium`)
1. `MainActivity.onCreate` (`MainActivity.kt:152`) logs WebView major version (`< 125` only logs a warning—never alerts the user), sets `decorFitsSystemWindows(false)`, attaches `EditorWebView`, starts `FolderPickerIpc`, and calls `startForegroundService(ServerService.startIntent)`.
2. `ServerService.initializeAndLaunchServer()` (`ServerService.kt:128`) verifies/extracts `.tar.gz` via `TarArchiveInputStream` + `DigestInputStream` SHA-256 check (`ServerInstaller.kt:320-377`), seeds settings, copies `preload-platform-shim.js`, `cacert.pem`, and `vscodium-open-folder` extension, symlinks `librg.so`, and starts `ServerProcess`.
3. `ServerProcess` (`ServerProcess.kt:213-264`) polls `http://127.0.0.1:<port>/version` (falling back to `/?tkn=<token>`) with `250ms * 1.5` backoff capped at `2000ms` up to `READINESS_TIMEOUT_MS = 60_000L`, and ALSO triggers `onReady` early upon matching stdout `"Extension host agent listening on"` or `"Web UI available at"` (`ServerProcess.kt:34-36, 237-242`).
4. **Failure Paths & Gaps**:
   - **Cold cache after app update**: No per-version `webView.clearCache(true)` (`VS Code` `/static` assets carry `max-age=31536000`), risking mixed JS/CSS bundles and blank/broken workbench after an upgrade.
   - **Readiness loop bug**: `ServerProcess.kt:265` waits for `proc.waitFor()`; if `pollJob` hits 60s without readiness while Node hangs silently, `pollJob` exits cleanly at `ServerProcess.kt:262` and `proc.waitFor()` **blocks indefinitely** without killing/restarting the hung process!
   - **Retry loop flaw**: `crashCount` (`ServerProcess.kt:125`) increments up to `MAX_CRASH_RETRIES = 3`, has **no jitter**, **never resets after sustained uptime**, and **treats fatal errors (missing `libnode.so`, unreadable script, checksum mismatch, SIGILL/SIGABRT) the same as transient port/startup errors**.

---

## 5. Storage & File System

| Aspect | Reference (`VSCodroid`) | Ours (`VSCodium`) |
| --- | --- | --- |
| Primary model | App-private `filesDir` + SAF (`OpenDocumentTree`) + hash-named local mirror & two-way sync | App-private `filesDir/workspace` + `MANAGE_EXTERNAL_STORAGE` + `OpenDocumentTree` (`StoragePathResolver.kt:23-89`) |
| Paths & Env | `HOME`, `TMPDIR`, `projects` inside `filesDir` | `HOME=$filesDir/home`, `TMPDIR=$cacheDir/tmp`, `--server-data-dir=$filesDir/vscode/server-data`, `--user-data-dir=$filesDir/vscode/user-data`, `--extensions-dir=$filesDir/vscode/extensions`, workspace `$filesDir/workspace` (`ServerInstaller.kt:71-89`, `ServerProcess.kt:187-202`) |
| Settings seeding | Seeds settings cleanly without overwriting user edits | `ServerInstaller.seedDefaultSettingsIfNeeded` (`ServerInstaller.kt:413-474`) seeds `files.dialog.defaultPath` + `sh` terminal profile in `User`, `Machine`, and `server-data/data/Machine` |
| Open Folder flow | Custom `Explorer` / SAF coordinator | Built-in `vscodium-open-folder` extension (`assets/extensions/vscodium-open-folder/extension.js`) overrides Open Folder commands to prompt "In the app's storage" vs "On the device", writing atomic `pick-folder.req` -> `FolderPickerIpc` -> `MANAGE_EXTERNAL_STORAGE` + `OpenDocumentTree` -> real POSIX path |

**Owner Decision (#2 — Storage Permission & Play Store Policy)**:
- **Keep `MANAGE_EXTERNAL_STORAGE` with direct POSIX paths** (`StoragePathResolver` + `vscodium-open-folder`), rather than implementing VSCodroid's SAF local mirror sync.
- **Google Play Store Restriction**: Declaring `MANAGE_EXTERNAL_STORAGE` triggers Google Play's All Files Access policy review; apps without an approved file-manager/backup core-use justification cannot ship with this permission on Google Play without switching models.
- **SAF Mirror Sync Status**: Marked as **deferred, only if publishing on Google Play**.

---

## 6. Terminal & Shell Execution

- **Reference (`VSCodroid`)**: Compiles `node-pty` against Android NDK (`scripts/build-native-addons.sh`), runs PtyHost in `worker_threads` (`patches/0009`), and bundles Termux `bash` + core CLI utilities.
- **Ours (`VSCodium`)**:
  - `ServerInstaller.kt:454-469` configures `terminal.integrated.defaultProfile.linux = "sh"` pointing to `/system/bin/sh`.
  - `ServerProcess.kt:202-206` exports `SHELL=/system/bin/sh`, `TERM=xterm-256color`, `COLORTERM=truecolor`, and `PATH` + `LD_LIBRARY_PATH` including `nativeLibraryDir`.
  - **Owner Decision (#1 — Server Rebuild Guardrails)**: Keep the existing upstream tarball + `server-manifest.lock` intact on `main` as fallback. Run NDK `node-pty` + `/system/bin/sh` (no bundled `bash`, `git`, `python`, or extra tools) in a separate `workflow_dispatch`-only workflow (`.github/workflows/build-server-terminal-test.yml`) with NDK/Node caching, bounded `timeout-minutes`, and a side-by-side debug APK (`com.example.vscodium.terminaltest` / `vscodium-terminal-test-debug.apk`). Switching `main` requires only a single verified `server-manifest.lock` update after device verification.

---

## 7. Extension Pipeline & Native-Binary Limitations

- **Product & Gallery Config (`product.json` in tarball)**:
  - `extensionsGallery.serviceUrl = "https://open-vsx.org/vscode/gallery"`
  - `extensionsGallery.itemUrl = "https://open-vsx.org/vscode/item"`
  - `extensionsGallery.controlUrl` points to Eclipse Foundation `extensions.json`.
- **Platform Spoofing (`preload-platform-shim.js:9-23`)**:
  - Preloaded via `NODE_OPTIONS=--require=<filesDir>/preload-platform-shim.js` (`ServerProcess.kt:211`).
  - Redefines `process.platform` and `os.platform()` from `'android'` to `'linux'` so VS Code's `TargetPlatform` resolves to `linux-arm64` when querying Open VSX and installing extensions.
- **Native Binary Constraints (Verified)**:
  - Pure JS, TypeScript, WebAssembly (`.wasm`), LSP servers running on Node, theme/grammar, and webview extensions work unmodified.
  - Extensions shipping precompiled `linux-arm64` **glibc** native binaries or `.node` N-API addons linked against `libc.so.6` / `ld-linux-aarch64.so.1` **cannot execute on Android Bionic** unless rebuilt against Android NDK/Termux Bionic.
  - `build.gradle.kts` bundles `librg.so` + `libpcre2-8.so`, symlinked by `ServerInstaller.ensureRipgrepSymlinks` (`ServerInstaller.kt:379-401`) to `@vscode/ripgrep-universal/bin/linux-arm64/rg` and `@vscode/ripgrep/bin/rg` so workspace text search works natively.

---

## 8. Networking Architecture, Request Ownership & Smart DNS / Routing

### Request Ownership Analysis (`server-main.js` & `workbench.js` Inspection)
1. **Node Server (`libnode.so`, Bionic + `libcares.so`)** owns:
   - Open VSX Marketplace catalog queries (`https://open-vsx.org/vscode/gallery/...`).
   - `.vsix` extension archive downloads and redirects (Open VSX CDN / GitHub release objects).
   - Built-in extension host `fetch()` / `node:http` / `node:https` / `net.createConnection` (with `autoSelectFamily: true` in `server-main.js`, via `@vscode/proxy-agent` where configured).
2. **Android WebView (Chromium network stack)** owns:
   - Localhost workbench HTML/JS/CSS/WebSocket traffic (`http://127.0.0.1:<port>/...` + `ws://127.0.0.1:<port>/...`).
   - Browser-side extension icon/README fetches and Marketplace web requests to `open-vsx.org` and `*.vscode-cdn.net` if rendered in-page.
   - `<link rel="preconnect">` in top workbench HTML warms TLS/DNS connections early for `https://open-vsx.org`.

### Comparison with VSCodroid's `dns-proxy.js`
- VSCodroid (`assets/dns-proxy.js`) overrides `dns.lookup` in Node to serve an in-memory TTL cache because bundled static musl CLI binaries needed deterministic resolution and Android's Bionic `getaddrinfo` threadpool can stall on dead IPv6 routes.
- **Our Approach (Safe Clean-Room Smart DNS & Connection Reuse)**:
  - Keep **strictly system DNS resolution** via `libnode.so` (`libc.so` `getaddrinfo` via libuv threadpool / Android `netd`)—**no third-party DoH resolvers, no hardcoded external IPs, no proxies/mirrors, no TLS relaxation**.
  - Inside Node preload (`preload-platform-shim.js` / `preload-network-dns.js`):
    1. Call `dns.setDefaultResultOrder('ipv4first')` so dual-stack hosts don't stall waiting for broken mobile IPv6 routes before trying IPv4.
    2. Call `net.setDefaultAutoSelectFamilyAttemptTimeout(500)` (Node 24 Happy Eyeballs tuning) so dead address families fail over quickly instead of waiting multi-second defaults.
    3. Wrap `dns.lookup` with a **bounded-TTL, bounded-size in-memory cache** (`TTL = 60_000 ms`, `MAX_ENTRIES = 128`): preserves both callback `(err, address, family)` and `{ all: true }` `(err, [{address, family}])` contracts, reorders `{ all: true }` results IPv4-first while respecting explicit `{ family: 6 }`, **never caches errors or empty results**, and tracks debug timing metrics when `VSCODIUM_DEBUG_TIMING=1`.
    4. Configure `http.globalAgent` & `https.globalAgent` with connection reuse (`keepAlive = true`, `keepAliveMsecs = 15_000`, `maxSockets = 16`, `maxFreeSockets = 6`) so sequential Open VSX API calls and icon/VSIX fetches reuse warm TLS sessions.
    5. Pass extracted `cacert.pem` via `NODE_EXTRA_CA_CERTS` (`ServerProcess.kt`) so TLS verification has up-to-date root CAs without relaxing validation.
    6. Inject `<link rel="preconnect" href="https://open-vsx.org" crossorigin>` once in the top WebView workbench document (`WebViewConfigurator.kt`) for observed UI marketplace assets.

---

## 9. WebView, Input, Touch Controls & Layout

### Reference (`VSCodroid`)
- **Dual Insets Padding (`MainActivity.kt` / `ViewInsets.kt:22-134`)**: Applies `systemBars() | displayCutout()` padding on **both** the root container AND the `WebView` itself (`EXPL`: Chromium derives `env(safe-area-inset-*) = cutout - viewPadding`; without padding on `WebView`, `.titlebar-container` / header layout can collapse under display cutouts).
- **Focus & IME (`VSCodroidWebView.kt:79-101`, `KeyboardDismissal.kt`)**: Sets `isFocusable`, `isFocusableInTouchMode`, `ACTION_DOWN` focus recovery without consuming touch events, and `clearFocus()` + `requestFocus()` on rotation/resize.
- **Touch Accessory Bar (`ExtraKeyRow.kt`, `KeyInjector.kt`, `KeyMapping.kt`)**: Native Android horizontal row above the IME (`Ctrl`, `Alt`, `Shift`, `Esc`, `Tab`, `Home`, `End`, arrows, punctuation), with sticky one-shot modifiers and JS `beforeinput` + `compositionupdate` chord interceptor (`KeyInjector.kt:443-840`) so Gboard/IME compositions don't drop `Ctrl+P`, `Ctrl+C`, `Ctrl+Shift+P`, `Esc`, or `Tab`. Automatically hides/collapses when remaining screen height is too tight (landscape split with keyboard).
- **Theme Sync (`VSCodroidWebView.kt:188-320`, `ViewInsets.kt:113-134`)**: Reads `--vscode-editor-background`, remembers `lastPageColor` in `SharedPreferences`, calls `paintWindow()` (`WindowInsetsControllerCompat` light/dark status & nav bar icons), and uses `WebViewCompat.postVisualStateCallback` before revealing.

### Ours (`VSCodium`)
- Currently applies `WindowInsets` only to `container` (`MainActivity.kt:185-199`), **not** to `webView`.
- Has `EditorWebView` (`IME_FLAG_NO_EXTRACT_UI | IME_FLAG_NO_FULLSCREEN`, `MainActivity.kt:43-51`), `ClipboardBridge` with constant-time XOR token compare (`ClipboardBridge.kt:83-90`), and basic responsive CSS (`WebViewConfigurator.kt:266-318`).
- **Missing**: Touch accessory bar + `beforeinput` chord injection, panel/settings CSS clamping for phones (`min-width` overflow in Settings/Panels), dynamic `lastPageColor` theme sync & status-bar contrast adaptation, `onJsBeforeUnload` confirmation, WebView `< 125` user notice, renderer crash circuit breaker, and background resume probe/reload.

---

## 10. Gap Table (`Reference` vs `Ours`)

| Area | Reference (`file:line`) | Ours (`file:line`) | Gap | Value | Risk | Effort |
| --- | --- | --- | --- | --- | --- | --- |
| Cutout & WebView Insets | `ViewInsets.kt:22-134`; `MainActivity.kt` cutout padding on WebView | `MainActivity.kt:185-199` pads `container` only | Chromium `env(safe-area-inset-*)` miscomputes when `webView` lacks cutout padding | High | Low | Low |
| Touch Controls (Extra Key Bar) | `ExtraKeyRow.kt:77-660`; `KeyInjector.kt:47-840` | None (`EditorWebView` only) | Impossible to type `Ctrl+C/P/S`, `Esc`, `Tab`, arrows cleanly on soft keyboards | High | Low | Medium |
| Retry & Process Supervision | `ProcessManager.kt`; `NodeService.kt:52-292` | `ServerProcess.kt:122-301`; `ServerService.kt:73-174` | Linear retry without jitter; `crashCount` never resets after healthy uptime; permanent errors retried 3x; hung server at 60s readiness timeout blocks `waitFor()` forever; `ACTION_STOP` skips `stop()` | High | Low | Low |
| Renderer Crash & Resume Recovery | `VSCodroidWebViewClient.kt:1452-1500`; `MainActivity` resume/cache drop | `MainActivity.kt:663-674` unconditional reload; no resume check; no cache drop | Infinite crash-reload loop on OOM; stale `/static` cache after APK upgrade; dead WS after long background | High | Low | Low |
| Network, Smart DNS & TLS CAs | `assets/dns-proxy.js`; `NODE_EXTRA_CA_CERTS` | `preload-platform-shim.js:1-31`; `ServerInstaller.kt:92`; `ServerProcess.kt:199-212` | No `ipv4first`, no Happy Eyeballs timeout tuning, no bounded DNS lookup cache, no `http/https.globalAgent.keepAlive`, `cacert.pem` extracted but never passed via `NODE_EXTRA_CA_CERTS` | High | Low | Low |
| Phone Viewport & Dialog CSS | `VSCodroidWebView.kt`; `patches/` | `WebViewConfigurator.kt:278-290` | Missing Settings split-view shrink (`min-width: 0`), horizontal panel width clamp (`max-width: 100vw`), landscape short-screen compactness, and scrollable panels | Medium | Low | Low |
| Theme Color & Status Bar Sync | `VSCodroidWebView.kt:119,188-290`; `ViewInsets.kt:113-134` | `MainActivity.kt:170-173` hardcoded `#181A1F` & dark bars | Light themes keep light icons on dark status/nav bar and flash dark `#181A1F` on reload | Medium | Low | Low |
| WebView `< 125` Notice & `onJsBeforeUnload` | `WebViewVersion.kt:16-69`; `VSCodroidWebChromeClient` | `MainActivity.kt:160-163` log-only; no `onJsBeforeUnload` | Outdated WebView users get silent white/black screen; dirty-file navigation lacks prompt | Medium | Low | Low |
| URL & Security Hardening | `VSCodroidWebViewClient.kt:1506-1515` | `WebViewConfigurator.kt:140,153` (`contains("127.0.0.1")`) | Substring match instead of strict `Uri.host` check; error page lacks Copy Diagnostics button | Low | Low | Low |
| Working Terminal (`node-pty`) & Worker PtyHost | `scripts/build-native-addons.sh`; `patches/0009` | `scripts/build-server.sh`; `android-patches/001..003` (unused by `server-manifest.lock`) | Staged tarball is upstream glibc; requires ~1–2h NDK/Gulp rebuild + CI artifact swap | High | Medium | High |
| SAF Two-Way Mirror Sync | `StorageManager` SAF mirror | `MANAGE_EXTERNAL_STORAGE` + `StoragePathResolver.kt:23-89` | App already has working `OpenDocumentTree` + real POSIX path resolution | Low | High | High |

---

## 11. Ranked Backlog (`Build Now` vs `Defer`)

### Implemented & Ready
1. **B1 — Smart Server Retry, Supervision & Crash/Resume Circuit Breakers** (`ServerRetryPolicy.kt`, `WebViewCrashGuard.kt`, `ServerProcess.kt`, `ServerService.kt`, `MainActivity.kt`)
2. **B2 — Smart DNS Cache, Happy Eyeballs Tuning, Keep-Alive & `NODE_EXTRA_CA_CERTS`** (`preload-network-dns.js` + `preload-platform-shim.js`, `ServerInstaller.kt`, `ServerProcess.kt`, `WebViewConfigurator.kt`)
3. **B3 — Auto-Wrapping Touch Controls Accessory Bar & Soft-Keyboard Chord Injector** (`TouchAccessoryBar.kt` with responsive `WrapRowLayout`, `WebKeyInjector.kt`, `MainActivity.kt`)
4. **B4 — Cutouts, UI Auto-Wrap CSS & Editor Word Wrap, Theme Sync, Cache Drop, Low-Storage Check & WebView Safeguards** (`MainActivity.kt`, `WebViewConfigurator.kt`, `ServerInstaller.kt`, `WebViewVersionGuard.kt`, `ThemeColorHelper.kt`, `strings.xml`, `ThirdPartyNotices.txt`)
5. **B5 — Separate Side-by-Side Terminal Rebuild Workflow** (`.github/workflows/build-server-terminal-test.yml`, `workflow_dispatch`-only, NDK + Node header caching, `com.example.vscodium.terminaltest` APK artifact, leaves `main` `server-manifest.lock` untouched).

### Deferred
1. **D1 — Execute Workflow 1 CI on Separate Branch & Verify Terminal APK On-Device**
   - Requires pushing `.github/workflows/build-server-terminal-test.yml` to a separate branch in GitHub Actions and running `workflow_dispatch` (container lacks git remote / Android NDK / 8 GB Gulp server build environment).
2. **D2 — Native Toolchain Add-on Packs (Bash / Git / Python / Clang)**
   - Explicitly excluded per terminal scope decision unless requested later.
3. **D3 — SAF Local Mirror Sync (Replacing `MANAGE_EXTERNAL_STORAGE`)**
   - **Deferred, only if publishing on Google Play** (owner decision: keep `MANAGE_EXTERNAL_STORAGE` + `StoragePathResolver` direct POSIX paths).

---

## 12. Security & Privacy Invariants

1. **Loopback Only**: Node binds strictly `--host=127.0.0.1` (`ServerProcess.kt:184`) with a per-launch 128-bit `SecureRandom` token (`token_<port>.txt`, mode `0600`, `ServerProcess.kt:130-140`).
2. **Bridge Auth**: `ClipboardBridge` (`ClipboardBridge.kt:83-90`) and any new JS theme bridge (`ThemeBridge`) verify either per-session constant-time token or main-frame loopback origin; `allowFileAccess = false` & `allowContentAccess = false` remain disabled.
3. **DNS & TLS Integrity**: Zero third-party DoH, proxies, or custom mirrors; TLS certificates verified using Android/bundled OpenSSL CAs + `cacert.pem` (`NODE_EXTRA_CA_CERTS`) without `rejectUnauthorized: false` or custom SSL bypasses.
4. **Log Sanitization**: Server logs and error copy diagnostics redact `currentToken` (`ServerProcess.kt:79`).

---

## 13. Instance Hub Architecture & Isolation Model

- **Launcher & Activity Split**: `HubActivity` (`MAIN`/`LAUNCHER`, Jetpack Compose Material 3 + `HubViewModel` + `HubTheme`) replaces `MainActivity` as entry point and triggers the Part 3 cold-start `MANAGE_EXTERNAL_STORAGE` prompt once per process (`AllFilesAccessHelper`). Selecting an instance opens `InstanceActivity` (fullscreen `EditorWebView` + `TouchAccessoryBar`). Android Back (when WebView has no workbench history) and the built-in `vscodium.returnToHub` command (`FolderPickerIpc` `action="returnToHub"`) return to `HubActivity` without stopping the running server.
- **Persistent Metadata Store (`InstanceStore.kt`, `InstanceConfig.kt`)**: Atomic versioned JSON catalog at `filesDir/instances.json` (`SCHEMA_VERSION = 1`, temp file + `fd.sync()` + rename), validated against UUID format, canonical path containment, duplicate names, readable start folders, strict JSON object syntax, protected env keys (`HOME`, `TMPDIR`, `PATH`, `LD_LIBRARY_PATH`, `NODE_OPTIONS`, `XDG_*`, `SHELL`, `TERM`, `COLORTERM`, `NODE_EXTRA_CA_CERTS`, `VSCODE_*`, `VSCODIUM_*`), memory bounds (`[128 MB, deviceTotalMB]`), and `<publisher>.<name>` extension IDs.
- **Directory Isolation & Legacy Upgrade Migration**:
  - New instances store state under `filesDir/instances/<uuid>/{user-data,extensions,server-data,home,tmp,ipc}`.
  - On first launch after upgrade (`!instances.json.exists()` and legacy dirs exist), `InstanceStore.ensureMigrated` creates one `"Default"` instance (`usesLegacyPaths = true`) pointing in-place to `filesDir/vscode/{user-data,extensions,server-data}`, `filesDir/home`, `cacheDir/tmp`, and `filesDir/ipc` with zero file copying or deletion. Fresh installs start with an empty list.
  - Deleting an instance removes only `instances/<uuid>/` and its Chromium WebView profile; external folders and legacy directories are never deleted.
- **Multi-Instance Service & Server Wiring (`ServerService.kt`, `ServerProcess.kt`, `ServerInstaller.kt`)**:
  - Single foreground `ServerService` supervises up to `MAX_RUNNING_INSTANCES = 2` concurrent `ServerProcess` children under one notification (tapping returns to `HubActivity`). Starting a 3rd returns `StartResult.LimitReached` and prompts `"Stop another running instance first (limit 2)."`.
  - Shared read-only server runtime (`filesDir/server/<sha>`) extracts under `ServerInstaller.installLock`. Per-instance `settingsJson` merges recursively into `User/settings.json`; `startFolder` maps to `--default-folder`; `preinstalledExtensions` pass `--start-server --install-extension=<id>`; `nodeMemoryMb` drives `--max-old-space-size`; `envVars` apply before protected isolation vars.
  - Each instance attempts its persisted loopback `port` on startup attempt 1 with ephemeral fallback on bind conflict, preserving stable `127.0.0.1:<port>` origin state across restarts.
- **Browser Isolation**: `InstanceActivity` attaches a dedicated WebView profile `instance_<uuid>` via `WebViewCompat.setProfile` when `WebViewFeature.MULTI_PROFILE` is supported, isolating cookies, localStorage/IndexedDB, and HTTP cache cleanly alongside per-instance loopback ports. **Organizational Boundary Note**: All instances still execute under the app's single Linux/Android UID and share device-level `MANAGE_EXTERNAL_STORAGE` permissions when granted.

