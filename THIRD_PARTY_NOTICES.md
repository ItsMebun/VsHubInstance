# Third-Party Notices

This application bundles third-party open-source runtime components and tools. Each component retains its respective license and copyright.

## Core Workbench & Runtime
- **VSCodium** (`reh-web-linux-arm64`) — MIT License (`https://github.com/VSCodium/vscodium`)
- **Node.js LTS** (`libnode.so`) — MIT License (`https://nodejs.org/`)
- **ICU** (`libicudata79.so`, `libicui18n79.so`, `libicuuc79.so`) — Unicode License
- **OpenSSL** (`libcrypto3.so`, `libssl3.so`) — Apache-2.0 (`https://www.openssl.org/`)
- **SQLite** (`libsql3.so`) — Public Domain
- **zlib** (`libz1.so`) — Zlib License
- **c-ares** (`libcares.so`) — MIT License
- **PCRE2** (`libpcre2-8.so`) — BSD-3-Clause
- **libc++ / libandroid-support** — Apache-2.0 WITH LLVM-exception / Apache-2.0

## Bundled Native CLI Tools (`tools-manifest.lock`)
- **GNU Bash** (`libt_bash.so`) — GPL-3.0-or-later (`https://www.gnu.org/software/bash/`)
- **GNU Readline** (`libt_readline.so`) — GPL-3.0-or-later
- **GNU libiconv** (`libt_icv.so`) — LGPL-2.1-or-later
- **ncurses** (`libt_ncurses.so`, `libt_clear.so`, `libt_tset.so`, terminfo) — MIT
- **BusyBox** (`libt_busybox.so`, `libt_bbcore.so`) — GPL-2.0-only (`https://busybox.net/`)
- **libandroid-selinux** (`libt_selinux.so`) — Apache-2.0
- **ripgrep** (`librg.so`) — MIT OR Unlicense
- **Git** (`libt_git.so`, `libt_githttp.so`, `git-core`) — GPL-2.0-only (`https://git-scm.com/`)
- **less** (`libt_less.so`) — GPL-3.0-or-later OR BSD-2-Clause
- **curl / libcurl** (`libt_curl.so`, `libt_cl.so`) — curl License
- **nghttp2 / nghttp3 / ngtcp2** (`libt_ngh2.so`, `libt_ngh3.so`, `libt_ngtp.so`, `libt_ngtp_ossl.so`) — MIT
- **libssh2** (`libt_sh.so`) — BSD-3-Clause
- **ca-certificates** (`cert.pem`) — MPL-2.0
- **OpenSSH** (`libt_ssh.so`, `libt_scp.so`, `libt_sftp.so`, `libt_sshkeygen.so`, `libt_sshagent.so`, `libt_sshadd.so`, `libt_sshkeyscan.so`, `libt_sshpkcs11.so`, `libt_sshsk.so`) — BSD-2-Clause AND BSD-3-Clause AND ISC
- **ldns / libedit / libandroid-glob / libresolv-wrapper** — BSD-3-Clause
- **MIT Kerberos (krb5)** (`libt_gsskrb5.so`, `libt_krb5.so`, `libt_k5cryp.so`, `libt_comerr.so`, `libt_krb5sup.so`) — MIT

## Bundled GNU C Library Compatibility Runtime (Termux `termux-glibc`)
- **GNU C Library (glibc)** (`libg_ld.so` / `ld-linux-aarch64.so.1`, `libg_c.so` / `libc.so.6`, `libg_m.so` / `libm.so.6`, `libg_pthread.so` / `libpthread.so.0`, `libg_dl.so` / `libdl.so.2`, `libg_rt.so` / `librt.so.1`, `libg_resolv.so` / `libresolv.so.2`, `libg_util.so` / `libutil.so.1`, `libg_nss_files.so` / `libnss_files.so.2`, `libg_nss_dns.so` / `libnss_dns.so.2`) — **LGPL-2.1-or-later AND GPL-2.0-or-later** (`https://packages.termux.dev/apt/termux-glibc/`, upstream source `https://www.gnu.org/software/libc/`)
  - Provided unmodified in binary functionality (only Termux-specific prefix strings and `PT_INTERP` path strings neutralized for Android) to support running dynamically linked `linux-arm64` extension binaries via user-space loader trampoline.
  - Corresponding LGPL/GPL source code for the pinned `glibc 2.44` Termux build is available from the upstream Termux `termux-glibc` repositories (`https://github.com/termux-pacman/glibc-packages` / GNU glibc `2.44`).
