# Third-Party Notices

**VSCodium Android** is an independent, unofficial Android port and APK wrapper. It is not affiliated with, endorsed by, or maintained by the upstream **VSCodium** desktop project or **Microsoft Corporation**.

This repository's original Android wrapper source code is licensed under the MIT License (`LICENSE`). Built APKs also incorporate or bundle upstream VSCodium, Visual Studio Code – Code-OSS, third-party open-source components, icons, libraries, and standalone runtime binaries. Each component remains governed by its respective license and copyright notice. Full license texts are stored in [`LICENSES/`](LICENSES/) in this repository and packaged inside the APK under `assets/licenses/`.

## Upstream Editor & Android Client Components
- **VSCodium (Upstream Desktop/Web Workbench)** (`reh-web-linux-arm64` `1.143.17232`) — MIT License (`LICENSES/MIT.txt`, `https://github.com/VSCodium/vscodium`)
  - Copyright (c) 2018-present The VSCodium contributors.
  - Copyright (c) 2018-present Peter Squicciarini.
  - Note: Bundled as the underlying web server/workbench runtime inside the Android APK; this Android wrapper is maintained independently from the official VSCodium desktop releases.
- **Visual Studio Code – Code-OSS** — MIT License (`LICENSES/MIT.txt`, `https://github.com/microsoft/vscode`)
  - Copyright (c) 2015-present Microsoft Corporation.
- **VSCodroid** — MIT License (`LICENSES/MIT.txt`, `https://github.com/rmyndharis/VSCodroid`)
  - Copyright (c) VSCodroid contributors.
  - Adapted components: edge-to-edge `WindowInsets` & cutout handling, WebView focus/clipboard bridge, touch modifier accessory bar & `beforeinput` chord injection, WebView version guard, theme-color contrast sync, per-upgrade WebView cache reset, Pty Host worker-thread adaptation, webview service-worker patch, and NDK `node-pty` build scripts.
- **AndroidX (`core-ktx`, `activity-compose`, `lifecycle-viewmodel-compose`, `webkit`, `test`) & Jetpack Compose (`material3`, `ui`)** — Apache-2.0 (`LICENSES/Apache-2.0.txt`)
  - Copyright (c) The Android Open Source Project.
- **Kotlin & `kotlinx.coroutines`** — Apache-2.0 (`LICENSES/Apache-2.0.txt`)
  - Copyright (c) JetBrains s.r.o. and contributors.
- **Apache Commons Compress** (`1.26.2`) — Apache-2.0 (`LICENSES/Apache-2.0.txt`)
  - Copyright (c) The Apache Software Foundation.
- **Zstandard JNI (`zstd-jni` `1.5.6-3`)** — BSD-2-Clause (`LICENSES/BSD-2-Clause.txt`; bundled Zstd native library under BSD-3-Clause)
  - Copyright (c) Luben Karavelov.
- **Lucide Icons** (`folder-cog`, `sliders-horizontal`, `gauge`, `puzzle` in `app/src/main/res/drawable/ic_tab_*.xml`) — ISC License / Feather portions MIT (`LICENSES/ISC.txt`, `https://lucide.dev`)
  - Copyright (c) Lucide Contributors.
- **Mozilla CA Certificate Store** (`app/src/main/assets/certs/cacert.pem` / `etc/tls/cert.pem`) — MPL-2.0 (`LICENSES/MPL-2.0.txt`, `https://curl.se/docs/caextract.html`)
- **Test-Only Dependencies** (not shipped in APK): **Robolectric** (`MIT`), **JUnit 4** (`EPL-1.0`); **Playwright** (`Apache-2.0`, dev snapshot harness).

## Server Runtime Dependencies (`server-manifest.lock`)
- **Node.js LTS** (`libnode.so`, Node.js headers) — MIT and BSD-style Licenses (`LICENSES/MIT.txt`, `https://nodejs.org/`)
  - Copyright Node.js contributors.
- **`node-pty` (`1.2.0-beta.15`, `libpty.so`) & `node-addon-api` (`7.1.1`)** — MIT License (`LICENSES/MIT.txt`, `https://github.com/microsoft/node-pty`)
  - Copyright (c) Microsoft Corporation / Node.js contributors.
- **ICU** (`libicudata79.so`, `libicui18n79.so`, `libicuuc79.so`) — Unicode-3.0 (`LICENSES/Unicode-3.0.txt`)
- **OpenSSL** (`libcrypto3.so`, `libssl3.so`) — Apache-2.0 (`LICENSES/Apache-2.0.txt`, `https://www.openssl.org/`)
- **SQLite** (`libsql3.so`) — Public Domain
- **zlib** (`libz1.so`) — Zlib License (`LICENSES/Zlib.txt`, `https://zlib.net/`)
- **c-ares** (`libcares.so`) — MIT License (`LICENSES/MIT.txt`)
- **PCRE2** (`libpcre2-8.so`) — BSD-3-Clause WITH PCRE2-exception (`LICENSES/PCRE2.txt`, `https://github.com/PCRE2Project/pcre2`)
  - Copyright (c) University of Cambridge, Philip Hazel, Zoltan Herczeg.
- **libc++ / libandroid-support** — Apache-2.0 WITH LLVM-exception / Apache-2.0 (`LICENSES/Apache-2.0.txt`)

## Bundled Native CLI Tools (`tools-manifest.lock`)
- **GNU Bash** (`libt_bash.so`, `5.3.20`) — GPL-3.0-or-later (`LICENSES/GPL-3.0.txt`, `https://www.gnu.org/software/bash/`)
- **GNU Readline** (`libt_readline.so`, `8.3.6`) — GPL-3.0-or-later (`LICENSES/GPL-3.0.txt`)
- **GNU libiconv** (`libt_icv.so`, `1.19.1`) — LGPL-2.1-or-later (`LICENSES/LGPL-2.1.txt`)
- **ncurses & ncurses-ui-libs** (`libt_ncurses.so`, `libt_clear.so`, `libt_tset.so`, `libt_panelw.so`, terminfo) — MIT (`LICENSES/MIT.txt`)
- **BusyBox** (`libt_busybox.so`, `libt_bbcore.so`, `1.38.0-1`) — GPL-2.0-only (`LICENSES/GPL-2.0.txt`, `https://busybox.net/`)
- **libandroid-selinux** (`libt_selinux.so`) — Apache-2.0 (`LICENSES/Apache-2.0.txt`)
- **ripgrep** (`librg.so`, `16.0.0`) — MIT OR Unlicense (`LICENSES/MIT.txt`, `https://github.com/BurntSushi/ripgrep`)
  - Copyright (c) Andrew Gallant.
- **Git** (`libt_git.so`, `libt_githttp.so`, `git-core` helpers/templates, `2.56.1-1`) — GPL-2.0-only (`LICENSES/GPL-2.0.txt`, `https://git-scm.com/`)
- **less** (`libt_less.so`, `710`) — GPL-3.0-or-later OR BSD-2-Clause (`LICENSES/BSD-2-Clause.txt` / `LICENSES/GPL-3.0.txt`)
- **curl / libcurl** (`libt_curl.so`, `libt_cl.so`) — curl License (`LICENSES/curl.txt`, `https://curl.se/`)
- **nghttp2 / nghttp3 / ngtcp2** (`libt_ngh2.so`, `libt_ngh3.so`, `libt_ngtp.so`, `libt_ngtp_ossl.so`) — MIT (`LICENSES/MIT.txt`)
- **libssh2** (`libt_sh.so`) — BSD-3-Clause (`LICENSES/BSD-3-Clause.txt`)
- **ca-certificates** (`cert.pem`) — MPL-2.0 (`LICENSES/MPL-2.0.txt`)
- **OpenSSH** (`libt_ssh.so`, `libt_scp.so`, `libt_sftp.so`, `libt_sshkeygen.so`, `libt_sshagent.so`, `libt_sshadd.so`, `libt_sshkeyscan.so`, `libt_sshpkcs11.so`, `libt_sshsk.so`, `10.6p2`) — BSD-2-Clause AND BSD-3-Clause AND ISC (`LICENSES/BSD-2-Clause.txt`, `LICENSES/BSD-3-Clause.txt`, `LICENSES/ISC.txt`)
- **ldns / libedit / libandroid-glob / libresolv-wrapper / libuuid** (`libt_ld.so`, `libt_ed.so`, `libt_glob.so`, `libt_reswrap.so`, `libuuid.so`) — BSD-3-Clause (`LICENSES/BSD-3-Clause.txt`)
- **libandroid-posix-semaphore** (`libt_posix_sem.so`) — BSD-2-Clause (`LICENSES/BSD-2-Clause.txt`)
- **MIT Kerberos (krb5)** (`libt_gsskrb5.so`, `libt_krb5.so`, `libt_k5cryp.so`, `libt_comerr.so`, `libt_krb5sup.so`) — MIT (`LICENSES/MIT.txt`)
- **Python 3.14** (`libt_python3.so`, `libpython3.14.so`, `libpython3.so`, `libpy_*.so`, stdlib) — Python-2.0 (`LICENSES/Python-2.0.txt`, `https://www.python.org/`)
- **pip** (`site-packages/pip`) — MIT (`LICENSES/MIT.txt`, `https://pip.pypa.io/`)
- **uv / uvx** (`libt_uv.so`, `libt_uvx.so`) — Apache-2.0 OR MIT (`LICENSES/Apache-2.0.txt`, `LICENSES/MIT.txt`, `https://docs.astral.sh/uv/`)
- **bzip2** (`libt_bz2.so`) — bzip2-1.0.6 (`LICENSES/bzip2-1.0.6.txt`)
- **libexpat / libffi** (`libt_expat.so`, `libffi.so`) — MIT (`LICENSES/MIT.txt`)
- **xz / liblzma** (`libt_lzma.so`) — 0BSD AND LGPL-2.1-or-later (`LICENSES/0BSD.txt`, `LICENSES/LGPL-2.1.txt`)
- **gdbm** (`libgdbm.so`, `libgdbm_compat.so`, `1.26-1`) — GPL-3.0-or-later (`LICENSES/GPL-3.0.txt`)
- **zstd** (`libt_zstd.so`, `1.6.0`) — BSD-3-Clause OR GPL-2.0-only (`LICENSES/BSD-3-Clause.txt` / `LICENSES/GPL-2.0.txt`)

## Bundled GNU C Library Compatibility Runtime (`termux-glibc`)
- **GNU C Library (`glibc` `2.44`)** (`libg_ld.so`, `libg_c.so`, `libg_m.so`, `libg_pthread.so`, `libg_dl.so`, `libg_rt.so`, `libg_resolv.so`, `libg_util.so`, `libg_nss_files.so`, `libg_nss_dns.so`) — **LGPL-2.1-or-later AND GPL-2.0-or-later** (`LICENSES/LGPL-2.1.txt`, `LICENSES/GPL-2.0.txt`).

## Modifications & Corresponding Source Code Availability (GPL / LGPL)
When building prebuilt APKs, `scripts/fetch-server.sh`, `scripts/fetch-tools.sh`, and `scripts/patch-elf-bionic.py` download the pinned binary packages listed in `tools-manifest.lock`, adapt ELF metadata (`PT_INTERP`, `SONAME`, `RPATH`, 16 KB segment alignment) and `/data/data/com.termux` prefix strings for Android execution, and adjust Termux-specific shell script paths without altering upstream program logic.

- **Corresponding Source Repositories & Pinned Versions**:
  - Termux Main recipes & patches: `https://github.com/termux/termux-packages` (versions pinned in `tools-manifest.lock`)
  - Termux `glibc 2.44` recipes & patches: `https://github.com/termux-pacman/glibc-packages`
  - Upstream sources: GNU Bash / Readline / libiconv / gdbm (`https://ftp.gnu.org/gnu/`), BusyBox (`https://busybox.net/downloads/`), Git (`https://mirrors.edge.kernel.org/pub/software/scm/git/`), XZ Utils (`https://tukaani.org/xz/`), GNU C Library `2.44` (`https://ftp.gnu.org/gnu/glibc/`).
- **Written Offer for Source Code (GPLv2 §3(b), GPLv3 §6(b), LGPLv2.1 §4(b))**:
  - For any prebuilt binary APK distribution of this software, the distributors offer—valid for at least three (3) years from the date of distribution—to provide to any third party, upon request via the repository's **Issues** page for no charge beyond the cost of physically performing source distribution (or free electronic download), a complete machine-readable copy of the corresponding source code and build/patching scripts for all GPL- and LGPL-licensed components bundled in that APK.
