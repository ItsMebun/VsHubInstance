# Native Terminal Toolchain Notes

This app bundles a self-contained ARM64 Bionic CLI toolchain alongside the Node.js VSCodium server so the integrated terminal provides interactive GNU `bash`, POSIX core utilities, `ripgrep`, `git`, `curl`, `less`, and `openssh` clients without requiring Termux or root.

## Architecture Overview

1. **Android `nativeLibraryDir` Constraint**:
   Android `W^X` / SELinux policies only allow `execve()` of packaged binaries from `context.applicationInfo.nativeLibraryDir` (`app/src/main/jniLibs/arm64-v8a/`) whose filenames follow `lib*.so`.
   - All native executables and shared libraries are staged in `app/src/main/jniLibs/arm64-v8a/` with short `libt_*.so` names (`librg.so` for ripgrep; `libcrypto3.so` / `libssl3.so` / `libz1.so` / `libpcre2-8.so` / `libandroid_support.so` for shared libs).
   - Executable invocations run either directly via `libt_bash.so` (`SHELL`), via `$filesDir/tools/bin/<name>` symlinks targeting `nativeLibraryDir`, or via `$GIT_EXEC_PATH` (`$filesDir/tools/git-core/*`) symlinks.

2. **Multi-Call BusyBox Dispatch**:
   Upstream Termux `busybox` separates a thin 4 KiB launcher (`libt_busybox.so`) from the core shared library (`libt_bbcore.so`, 856 KiB), checking `argv[0]` to dispatch 276 compiled applets (`sh`, `ash`, `ls`, `cat`, `grep`, `sed`, `awk`, `find`, `tar`, `gzip`, `diff`, `patch`, `ps`, `which`, `true`, `false`, `[`, `[[`, etc.).
   - Standalone libraries override overlapping applets (`clear` -> `libt_clear.so`, `less` -> `libt_less.so`, `rg` -> `librg.so`).

3. **Symlink Self-Test & `noexec` Fallback**:
   On startup, `ServerInstaller.testToolsBinExecutable` runs `<filesDir>/tools/bin/true` (`LD_LIBRARY_PATH=$nativeLibDir`).
   - If the filesystem permits executing symlinks into `nativeLibraryDir` (normal Android behavior), `$filesDir/tools/bin` is prepended to `PATH` and `tools/bin/sh` backs POSIX `sh`.
   - If the OEM/device blocks symlink execution (`noexec` / `EACCES`), `VSCODIUM_FALLBACK_FUNCS=1` and `ENV=$HOME/.vscodium-env.sh` are set, `tools/bin` is omitted from `PATH` (`sh` falls back to `/system/bin/sh`), and interactive shells define shell functions/aliases calling `libt_busybox.so <applet>` / `libt_git.so` / `libt_curl.so` / `libt_ssh.so` directly.

4. **ELF & Prefix Neutralization**:
   - `scripts/fetch-tools.sh` verifies SHA-256 checksums against `tools-manifest.lock`, checks `PT_LOAD p_align >= 0x4000` (16 KiB page compatibility), strips Perl/Tcl/Python helpers from `git-core`, rewrites shell script shebangs to `#!/system/bin/sh`, and validates all shipped shell scripts with `bash -n`.
   - `scripts/patch-elf-bionic.py` sets `DT_SONAME`, `DT_RPATH=$ORIGIN`, `PT_INTERP=/system/bin/linker64`, renames `DT_NEEDED` dependencies to `libt_*.so` / `libcrypto3.so` / `libssl3.so` / `libz1.so` / `libandroid_support.so`, and neutralizes hardcoded `/data/data/com.termux` strings in non-`libnode.so` `.rodata`/`.data` sections:
     - `_PATH_SSH_PROGRAM` -> `ssh\0` (`scp`/`sftp` resolve `ssh` via `PATH`)
     - `_PATH_BSHELL` -> `/system/bin/sh\0`
     - Remaining path prefixes -> `/system/etc/tmx_disab` (non-existent subdirectory under `0755` `/system/etc`, so `open`/`stat` returns `ENOENT` rather than `/dev/null/...`'s fatal `ENOTDIR` in OpenSSL; runtime env vars also override `OPENSSL_CONF=/dev/null`, `TERMINFO`, `SSL_CERT_FILE`, `CURL_CA_BUNDLE`, `GIT_SSL_CAINFO`, `GIT_EXEC_PATH`, `GIT_TEMPLATE_DIR`, `GIT_CONFIG_NOSYSTEM=1`).
    - `libnode.so` retains its read-only V8 heap snapshot unchanged so snapshot checksums stay valid; `ServerProcess.kt` and `preload-platform-shim.js` override `HOME`, `TMPDIR`, `SHELL`, `PATH`, `OPENSSL_CONF`, and `NODE_EXTRA_CA_CERTS` at process/worker startup.

5. **Per-Instance Isolation & Conflict Map**:
   - `HOME`, `TMPDIR`, `XDG_CONFIG_HOME`, `XDG_DATA_HOME`, `.bashrc`, `.bash_profile`, `.profile`, and `.gitconfig` live inside each instance's directory and are never shared across instances.
   - `.vscodium-env.sh` is app-managed and refreshed idempotently; `.bashrc`, `.bash_profile`, `.profile`, and `.gitconfig` are seeded only when missing so user edits persist.
   - App-managed env keys (`PATH`, `SHELL`, `HOME`, `TMPDIR`, `LD_LIBRARY_PATH`, `TERMINFO`, `SSL_CERT_FILE`, `OPENSSL_CONF`, `CURL_CA_BUNDLE`, `GIT_SSL_CAINFO`, `GIT_EXEC_PATH`, `GIT_TEMPLATE_DIR`, `GIT_CONFIG_NOSYSTEM`, `NODE_EXTRA_CA_CERTS`, `NODE_OPTIONS`) are protected in `InstanceRecord.PROTECTED_ENV_KEYS`.

## Staged Binaries & Shared Libraries (`app/src/main/jniLibs/arm64-v8a`)

| Tier | `.so` File | Upstream Binary / Lib | Package & Version | Uncompressed Size | Purpose & Direct Local Deps |
|---|---|---|---|---:|---|
| T1 | `libt_bash.so` | `bash` | `bash 5.3.20` | 880,416 B | Default interactive shell (`--login -i`); depends on `libt_readline.so`, `libt_icv.so`, `libandroid_support.so` |
| T1 | `libt_readline.so` | `libreadline.so.8.3` | `readline 8.3.6` | 321,912 B | Line editing & history for `bash`; depends on `libt_ncurses.so` |
| T1 | `libt_icv.so` | `libiconv.so` | `libiconv 1.19.1` | 1,083,488 B | Charset conversion for `bash` and `git` |
| T1 | `libt_clear.so` | `clear` | `ncurses 6.6.20260307+really6.5.20250830` | 7,872 B | Terminal screen clear utility; depends on `libt_ncurses.so` |
| T1 | `libt_tset.so` | `tset` | `ncurses 6.6.20260307+really6.5.20250830` | 17,760 B | Terminal reset/initialization utility; depends on `libt_ncurses.so` |
| T1 | `libt_ncurses.so` | `libncursesw.so.6.5` | `ncurses 6.6.20260307+really6.5.20250830` | 384,496 B | Wide-char terminal control library + `share/terminfo` |
| T1 | `libt_busybox.so` | `busybox` | `busybox 1.38.0-1` | 4,320 B | Multi-call launcher for 276 POSIX/GNU-style applets; depends on `libt_bbcore.so` |
| T1 | `libt_bbcore.so` | `libbusybox.so.1.38.0` | `busybox 1.38.0-1` | 876,576 B | Core BusyBox multi-call shared library; depends on `libt_selinux.so` |
| T1 | `libt_selinux.so` | `libandroid-selinux.so` | `libandroid-selinux 14.0.0.11-1` | 179,056 B | SELinux label stubs for BusyBox; depends on `libpcre2-8.so` |
| T1 | `librg.so` | `rg` | `ripgrep 15.2.0` | 4,868,920 B | Fast workspace search (`Search` view & CLI `rg`); depends on `libpcre2-8.so` |
| T1 | `libpcre2-8.so` | `libpcre2-8.so` | `pcre2 10.49` | 479,984 B | Regex engine shared by `librg.so` & `libt_selinux.so` |
| T1 | `libandroid_support.so` | `libandroid-support.so` | `libandroid-support 29-1` | 20,736 B | Bionic UTF-8/locale compatibility library |
| T2 | `libt_git.so` | `git` | `git 2.56.1` | 3,614,432 B | Git CLI (`git-upload-pack`, `git-receive-pack`, etc.); depends on `libt_icv.so`, `libpcre2-8.so`, `libz1.so`, `libt_less.so` |
| T2 | `libt_githttp.so` | `git-remote-http` | `git 2.56.1` | 2,110,904 B | Git `http`/`https`/`ftp` transport helper (`$GIT_EXEC_PATH`); depends on `libt_cl.so`, `libz1.so`, `libt_icv.so`, `libpcre2-8.so` |
| T2 | `libt_less.so` | `less` | `less 710` | 268,448 B | Default terminal & Git pager (`PAGER=less`); depends on `libt_ncurses.so` |
| T2 | `libt_curl.so` | `curl` | `curl 8.23.0` | 312,088 B | HTTP/HTTPS CLI transfer tool; depends on `libt_cl.so`, `libz1.so` |
| T2 | `libt_cl.so` | `libcurl.so` | `libcurl 8.23.0` | 988,536 B | TLS/HTTP client library; depends on `libt_ngh2.so`, `libt_ngh3.so`, `libt_ngtp.so`, `libt_ngtp_ossl.so`, `libt_sh.so`, `libssl3.so`, `libcrypto3.so`, `libz1.so` |
| T2 | `libt_ngh2.so` | `libnghttp2.so` | `libnghttp2 1.71.0` | 161,504 B | HTTP/2 framing library |
| T2 | `libt_ngh3.so` | `libnghttp3.so` | `libnghttp3 1.19.0` | 155,824 B | HTTP/3 framing library |
| T2 | `libt_ngtp.so` | `libngtcp2.so` | `libngtcp2 1.26.0` | 343,008 B | QUIC transport library |
| T2 | `libt_ngtp_ossl.so` | `libngtcp2_crypto_ossl.so` | `libngtcp2 1.26.0` | 44,936 B | QUIC OpenSSL crypto adapter |
| T2 | `libt_sh.so` | `libssh2.so` | `libssh2 1.11.1-2` | 248,232 B | SSH2 client library; depends on `libcrypto3.so`, `libz1.so` |
| T2 | `libcrypto3.so` | `libcrypto.so.3` | `openssl 1:3.6.5` | 5,213,680 B | OpenSSL 3 crypto library (`openssl`, `libcurl`, `libssh2`, `openssh`) |
| T2 | `libssl3.so` | `libssl.so.3` | `openssl 1:3.6.5` | 880,976 B | OpenSSL 3 TLS library (`libcurl`) |
| T2 | `libz1.so` | `libz.so.1.4` | `zlib 1.4` | 74,056 B | Compression library |
| T3 | `libt_ssh.so` | `ssh` | `openssh 10.6p2` | 756,928 B | OpenSSH client (`git` SSH remotes & remote shells); depends on `libcrypto3.so`, `libt_ld.so`, `libz1.so`, `libt_gsskrb5.so`, `libt_krb5.so`, `libt_reswrap.so` |
| T3 | `libt_scp.so` | `scp` | `openssh 10.6p2` | 181,472 B | Secure copy client (invokes `ssh` via `PATH`) |
| T3 | `libt_sftp.so` | `sftp` | `openssh 10.6p2` | 192,520 B | SFTP interactive client; depends on `libt_ed.so` |
| T3 | `libt_sshkeygen.so` | `ssh-keygen` | `openssh 10.6p2` | 418,344 B | SSH key generator & fingerprint tool |
| T3 | `libt_sshagent.so` | `ssh-agent` | `openssh 10.6p2` | 302,176 B | SSH authentication agent daemon |
| T3 | `libt_sshadd.so` | `ssh-add` | `openssh 10.6p2` | 324,512 B | SSH identity loader |
| T3 | `libt_sshkeyscan.so` | `ssh-keyscan` | `openssh 10.6p2` | 408,296 B | Host key scanner |
| T3 | `libt_sshpkcs11.so` | `ssh-pkcs11-helper` | `openssh 10.6p2` | 279,736 B | PKCS#11 SSH helper |
| T3 | `libt_sshsk.so` | `ssh-sk-helper` | `openssh 10.6p2` | 252,952 B | FIDO/SK SSH helper |
| T3 | `libt_ld.so` | `libldns.so` | `ldns 1.9.2` | 384,432 B | DNS/DNSSEC helper for OpenSSH |
| T3 | `libt_ed.so` | `libedit.so` | `libedit 20260512-3.1-0` | 197,096 B | Line editing for `sftp` |
| T3 | `libt_gsskrb5.so` | `libgssapi_krb5.so.2.2` | `krb5 1.22.3` | 279,808 B | GSSAPI Kerberos library (required by OpenSSH build) |
| T3 | `libt_krb5.so` | `libkrb5.so.3.3` | `krb5 1.22.3` | 773,128 B | Kerberos core library |
| T3 | `libt_k5cryp.so` | `libk5crypto.so.3.1` | `krb5 1.22.3` | 153,432 B | Kerberos crypto library |
| T3 | `libt_comerr.so` | `libcom_err.so.3.0` | `krb5 1.22.3` | 10,120 B | Kerberos common error table library |
| T3 | `libt_krb5sup.so` | `libkrb5support.so.0.1` | `krb5 1.22.3` | 42,864 B | Kerberos support library |
| T3 | `libt_glob.so` | `libandroid-glob.so` | `libandroid-glob 0.6-3` | 10,536 B | `glob()` compatibility for OpenSSH/`sftp` |
| T3 | `libt_reswrap.so` | `libresolv_wrapper.so` | `libresolv-wrapper 1.1.8` | 20,432 B | Bionic DNS resolver compatibility for OpenSSH |

Plus bundled TLS certificate bundle in `assets/tools/tools-support.tar.gz` (`etc/tls/cert.pem`, sourced from Termux `ca-certificates 1:2026.03.19`).

## Known Android Kernel / Environment Limits

- **No root / setuid**: Operations requiring `CAP_SYS_ADMIN` or root (`mount`, `chroot`, `su`, `chown` outside app UID) fail as expected under Android's app sandbox.
- **No Perl / Python / Tcl/Tk**: Non-POSIX Git helpers (`git-send-email`, `git-svn`, `git-gui`, `gitk`) are omitted to keep APK size reasonable. All standard Git CLI workflows (`clone`, `fetch`, `pull`, `push`, `commit`, `rebase`, `diff`, `log`, `status`, `stash`, `worktree`, `submodule`) are implemented in C or POSIX `/system/bin/sh` + BusyBox.
- **SSH Agent Sockets**: `ssh-agent` works when started inside a shell (`eval "$(ssh-agent -s)"`) with `$TMPDIR` pointed at the instance's writable temp directory (`AF_UNIX` sockets are created under `$TMPDIR/ssh-*`).
- **On-device Runtime Status**: ARM64 Bionic execution of the staged `libt_*.so` binaries is **UNVERIFIED** on physical hardware/emulator in this build container (no ADB/ARM64 device attached). APK packaging, ELF headers, 16 KiB `PT_LOAD` alignment, `DT_NEEDED` resolution, and zero `com.termux` string checks are verified automatically via `scripts/patch-elf-bionic.py --verify --strict-termux-strings` and `scripts/verify-apk.sh`.
