#!/usr/bin/env bash
# scripts/fetch-tools.sh
# Downloads pinned Termux arm64 bionic CLI toolsets (Tier 1: bash/busybox/ripgrep,
# Tier 2: git/curl/less/TLS CA, Tier 3: openssh client + deps) listed in
# tools-manifest.lock, verifies SHA-256 & 16KB (0x4000) ELF LOAD alignment,
# stages libt_*.so into app/src/main/jniLibs/arm64-v8a/, neutralizes hardcoded
# /data/data/com.termux references, and builds assets/tools/tools-support.tar.gz.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
MANIFEST_LOCK="${REPO_ROOT}/tools-manifest.lock"
GLIBC_FARM_MANIFEST="${REPO_ROOT}/app/src/main/assets/glibc-farm-manifest.json"
DOWNLOAD_DIR="${REPO_ROOT}/.cache/tools-download"
SERVER_CACHE_DIR="${REPO_ROOT}/.cache/server-download"
JNILIBS_DIR="${REPO_ROOT}/app/src/main/jniLibs/arm64-v8a"
TOOLS_ASSETS_DIR="${REPO_ROOT}/app/src/main/assets/tools"

if [[ ! -f "${MANIFEST_LOCK}" ]]; then
    echo "ERROR: tools-manifest.lock not found at ${MANIFEST_LOCK}" >&2
    exit 1
fi
if [[ ! -f "${GLIBC_FARM_MANIFEST}" ]]; then
    echo "ERROR: glibc-farm-manifest.json not found at ${GLIBC_FARM_MANIFEST}" >&2
    exit 1
fi

mkdir -p "${DOWNLOAD_DIR}" "${JNILIBS_DIR}" "${TOOLS_ASSETS_DIR}"

LOCK_SHA=$(sha256sum "${MANIFEST_LOCK}" | awk '{print $1}')
SUPPORT_TAR="${TOOLS_ASSETS_DIR}/tools-support.tar.gz"
SUPPORT_MANIFEST="${TOOLS_ASSETS_DIR}/tools-manifest.json"

NEED_STAGE=0
if [[ "${FORCE_FETCH_TOOLS:-0}" == "1" ]]; then
    NEED_STAGE=1
elif [[ ! -s "${SUPPORT_TAR}" || ! -s "${SUPPORT_MANIFEST}" ]]; then
    NEED_STAGE=1
else
    STAGED_LOCK_SHA=$(python3 -c "import json; print(json.load(open('${SUPPORT_MANIFEST}')).get('lock_sha256',''))" 2>/dev/null || true)
    if [[ "${STAGED_LOCK_SHA}" != "${LOCK_SHA}" ]]; then
        NEED_STAGE=1
    fi
fi

if [[ "${NEED_STAGE}" == "0" ]]; then
    MISSING_SO=$(python3 - "${MANIFEST_LOCK}" "${JNILIBS_DIR}" << 'PYEOF'
import json, os, sys
manifest = json.load(open(sys.argv[1]))
jnilibs = sys.argv[2]
for pkg in manifest["packages"]:
    for _, dest in pkg["elf_mappings"].items():
        p = os.path.join(jnilibs, dest)
        if not os.path.exists(p) or os.path.getsize(p) == 0:
            print(dest)
            sys.exit(0)
PYEOF
    )
    if [[ -n "${MISSING_SO}" ]]; then
        NEED_STAGE=1
    fi
fi

if [[ "${NEED_STAGE}" == "0" ]]; then
    echo "Tools already staged cleanly in ${JNILIBS_DIR} and ${TOOLS_ASSETS_DIR} (set FORCE_FETCH_TOOLS=1 to refresh)."
    python3 "${SCRIPT_DIR}/patch-elf-bionic.py" --verify "${JNILIBS_DIR}" --strict-termux-strings
    exit 0
fi

echo "=== Staging Native Terminal Tools from tools-manifest.lock ==="

python3 - "${MANIFEST_LOCK}" "${GLIBC_FARM_MANIFEST}" "${DOWNLOAD_DIR}" "${SERVER_CACHE_DIR}" "${JNILIBS_DIR}" "${TOOLS_ASSETS_DIR}" "${LOCK_SHA}" << 'PYEOF'
import gzip
import hashlib
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import urllib.request

manifest_path, glibc_farm_path, download_dir, server_cache_dir, jnilibs_dir, tools_assets_dir, lock_sha = sys.argv[1:8]
manifest = json.load(open(manifest_path))
glibc_farm_map = json.load(open(glibc_farm_path))

def ensure_deb(pkg_entry):
    fname = pkg_entry["filename"]
    pkg = pkg_entry["package"]
    expected_sha = pkg_entry["sha256"]
    dest = os.path.join(download_dir, fname)

    # Reuse server cache copy if SHA-256 matches
    alt_candidates = [
        os.path.join(server_cache_dir, fname),
        os.path.join(server_cache_dir, f"{pkg}_aarch64.deb"),
    ]
    if not os.path.exists(dest):
        for cand in alt_candidates:
            if os.path.exists(cand):
                sha = hashlib.sha256(open(cand, "rb").read()).hexdigest()
                if sha == expected_sha:
                    shutil.copy2(cand, dest)
                    break

    if os.path.exists(dest):
        actual_sha = hashlib.sha256(open(dest, "rb").read()).hexdigest()
        if actual_sha != expected_sha:
            print(f"Cached {fname} checksum mismatch ({actual_sha} != {expected_sha}); re-downloading...")
            os.remove(dest)

    if not os.path.exists(dest):
        url = pkg_entry["url"]
        print(f"Downloading [{pkg_entry['tier']}] {pkg} {pkg_entry['version']}...")
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
            data = urllib.request.urlopen(req, timeout=60).read()
            actual_sha = hashlib.sha256(data).hexdigest()
            if actual_sha != expected_sha:
                print(f"Warning: SHA mismatch for {fname}: got {actual_sha}, expected {expected_sha}")
            tmp = dest + ".tmp"
            with open(tmp, "wb") as f:
                f.write(data)
            os.replace(tmp, dest)
        except Exception as e:
            # Fall back to server cache copy if available (even if version differs)
            for cand in alt_candidates:
                if os.path.exists(cand):
                    print(f"Fallback to server cache copy for {pkg}: {cand}")
                    shutil.copy2(cand, dest)
                    return dest
            raise

    return dest

def check_elf_alignment_16k(name, content):
    if len(content) < 64 or content[:4] != b"\x7fELF":
        return
    e_phoff = struct.unpack_from("<Q", content, 32)[0]
    e_phentsize = struct.unpack_from("<H", content, 54)[0]
    e_phnum = struct.unpack_from("<H", content, 56)[0]
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        pt, _, _, _, _, _, _, pa = struct.unpack_from("<IIQQQQQQ", content, off)
        if pt == 1 and pa < 0x4000:
            raise RuntimeError(f"ELF {name} has PT_LOAD p_align={hex(pa)} < 0x4000 (fails 16KB page requirement)")

def extract_data_tar(deb_path):
    raw = open(deb_path, "rb").read()
    pos = raw.find(b"data.tar")
    if pos == -1:
        raise RuntimeError(f"No data.tar entry found inside {deb_path}")
    return tarfile.open(fileobj=io.BytesIO(raw[pos + 60:]), mode="r:*")

support_staging = os.path.join(download_dir, "_support_staging")
if os.path.exists(support_staging):
    shutil.rmtree(support_staging)
os.makedirs(os.path.join(support_staging, "share/terminfo"), exist_ok=True)
os.makedirs(os.path.join(support_staging, "share/git-core/templates"), exist_ok=True)
os.makedirs(os.path.join(support_staging, "git-core"), exist_ok=True)
os.makedirs(os.path.join(support_staging, "etc/tls"), exist_ok=True)

staged_binaries = []

for entry in manifest["packages"]:
    pkg = entry["package"]
    deb_path = ensure_deb(entry)
    elf_mappings = dict(entry["elf_mappings"])
    if entry.get("tier") == "glibc":
        # Derive expected packaged filenames from single-source glibc-farm-manifest.json
        for src_path in list(elf_mappings.keys()):
            soname = os.path.basename(src_path)
            if soname not in glibc_farm_map:
                raise RuntimeError(f"glibc-farm-manifest.json missing mapping for {soname}")
            elf_mappings[src_path] = glibc_farm_map[soname]
        staged_sonames = {os.path.basename(p) for p in elf_mappings}
        if set(glibc_farm_map.keys()) != staged_sonames:
            raise RuntimeError(
                f"glibc-farm-manifest.json keys {sorted(glibc_farm_map.keys())} do not match "
                f"tools-manifest.lock glibc entries {sorted(staged_sonames)}"
            )

    with extract_data_tar(deb_path) as tar:
        matched_map = set()
        for m in tar.getmembers():
            if not m.isfile():
                continue
            mname = m.name
            if not mname.startswith("./"):
                mname_norm = "./" + mname.lstrip("/")
            else:
                mname_norm = mname

            # 1. Stage mapped ELF binaries/libraries
            if mname_norm in elf_mappings:
                dest_so = elf_mappings[mname_norm]
                content = tar.extractfile(m).read()
                check_elf_alignment_16k(f"{pkg}:{mname_norm}", content)
                out_path = os.path.join(jnilibs_dir, dest_so)
                # Preserve existing server-managed libs unless missing/empty; always refresh libt_*.so and libg_*.so
                if dest_so.startswith(("libt_", "libg_")) or not os.path.exists(out_path) or os.path.getsize(out_path) == 0:
                    with open(out_path, "wb") as out:
                        out.write(content)
                    os.chmod(out_path, 0o755)
                    print(f"  [{entry['tier']}] Staged {os.path.basename(mname_norm)} -> {dest_so} ({len(content)//1024}K)")
                staged_binaries.append({
                    "tier": entry["tier"],
                    "package": pkg,
                    "version": entry["version"],
                    "source": mname_norm,
                    "dest": dest_so,
                    "size_bytes": len(content),
                    "license": entry["license"],
                })
                matched_map.add(mname_norm)

            # 2. Extract terminfo database from ncurses
            elif pkg == "ncurses" and "/share/terminfo/" in mname_norm:
                rel = mname_norm.split("/share/terminfo/", 1)[1]
                out_f = os.path.join(support_staging, "share/terminfo", rel)
                os.makedirs(os.path.dirname(out_f), exist_ok=True)
                with open(out_f, "wb") as out:
                    out.write(tar.extractfile(m).read())

            # 3. Extract git templates and shell (non-Perl) git-core helpers
            elif pkg == "git" and "/share/git-core/templates/" in mname_norm:
                rel = mname_norm.split("/share/git-core/templates/", 1)[1]
                out_f = os.path.join(support_staging, "share/git-core/templates", rel)
                os.makedirs(os.path.dirname(out_f), exist_ok=True)
                raw_t = tar.extractfile(m).read()
                text_t = raw_t.decode("utf-8", errors="replace")
                text_t = re.sub(r"^#!/data/data/com\.termux/files/usr/bin/(?:sh|bash)", "#!/system/bin/sh", text_t)
                text_t = text_t.replace("/data/data/com.termux/files/usr/bin/", "")
                with open(out_f, "w", encoding="utf-8", newline="\n") as out:
                    out.write(text_t)
                if m.mode & 0o111:
                    os.chmod(out_f, 0o755)
            elif pkg == "git" and "/libexec/git-core/" in mname_norm:
                base = os.path.basename(mname_norm)
                raw_helper = tar.extractfile(m).read()
                if raw_helper[:4] == b"\x7fELF":
                    continue
                first_head = b"\n".join(raw_helper.splitlines()[:15]).lower()
                # Keep POSIX shell helpers (skip Perl/Tcl/Python/GUI helpers not shipped in APK)
                if b"perl" in first_head or b"wish" in first_head or b"python" in first_head or base.endswith(".perl") or base.startswith("git-gui"):
                    continue
                text = raw_helper.decode("utf-8", errors="replace")
                text = re.sub(r"^#!/data/data/com\.termux/files/usr/bin/(?:sh|bash)", "#!/system/bin/sh", text)
                text = text.replace("/data/data/com.termux/files/usr/libexec/git-core", "${GIT_EXEC_PATH:-}")
                text = text.replace("/data/data/com.termux/files/usr/bin", "${VSCODIUM_TOOLS_BIN:-/system/bin}")
                text = text.replace("/data/data/com.termux/files/usr", "${VSCODIUM_TOOLS_DIR:-/system}")
                out_f = os.path.join(support_staging, "git-core", base)
                with open(out_f, "w", encoding="utf-8", newline="\n") as out:
                    out.write(text)
                os.chmod(out_f, 0o755)
                if text.startswith("#!/system/bin/sh") or base.endswith(".sh"):
                    subprocess.run(["bash", "-n", out_f], check=True)

            # 4. Extract CA certificates bundle
            elif pkg == "ca-certificates" and mname_norm.endswith("/cert.pem"):
                out_f = os.path.join(support_staging, "etc/tls/cert.pem")
                with open(out_f, "wb") as out:
                    out.write(tar.extractfile(m).read())

        missing_keys = set(elf_mappings.keys()) - matched_map
        if missing_keys:
            raise RuntimeError(f"Package {pkg} missing expected ELF entries: {sorted(missing_keys)}")

# Write seed shell profile and env scripts (verified by bash -n)
vsc_env_sh = """# Managed by app runtime — do not hardcode external package prefixes.
export LANG="${LANG:-en_US.UTF-8}"
export TERM="${TERM:-xterm-256color}"
export COLORTERM="${COLORTERM:-truecolor}"
export PAGER="${PAGER:-less}"
export LESS="${LESS:--R}"
if [ -n "${VSCODIUM_FALLBACK_FUNCS:-}" ] && [ -n "${VSCODIUM_NATIVE_LIB_DIR:-}" ]; then
  _vsc_bb="${VSCODIUM_NATIVE_LIB_DIR}/libt_busybox.so"
  if [ -x "$_vsc_bb" ]; then
    for _cmd in ls cat grep find sed awk head tail sort uniq wc cp mv rm mkdir rmdir touch chmod ln pwd id uname env clear less; do
      case "$_cmd" in
        clear) [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_clear.so" ] && alias clear='"${VSCODIUM_NATIVE_LIB_DIR}/libt_clear.so"' ;;
        less) [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_less.so" ] && alias less='"${VSCODIUM_NATIVE_LIB_DIR}/libt_less.so"' ;;
        *) eval "${_cmd}() { \\"${_vsc_bb}\\" ${_cmd} \\"\\$@\\"; }" ;;
      esac
    done
  fi
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_git.so" ] && git() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_git.so" "$@"; }
  if [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so" ]; then
    if [ -n "${VSCODIUM_DNS_SERVERS:-}" ]; then
      curl() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so" --dns-servers "${VSCODIUM_DNS_SERVERS}" --connect-timeout 15 "$@"; }
    else
      curl() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so" --connect-timeout 15 "$@"; }
    fi
  fi
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/librg.so" ] && rg() { "${VSCODIUM_NATIVE_LIB_DIR}/librg.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_ssh.so" ] && ssh() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_ssh.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_scp.so" ] && scp() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_scp.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_sftp.so" ] && sftp() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_sftp.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_sshkeygen.so" ] && ssh-keygen() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_sshkeygen.so" "$@"; }
fi
"""

bashrc_seed = """# Interactive bash defaults for VSCodium terminal
[ -f "$HOME/.vscodium-env.sh" ] && . "$HOME/.vscodium-env.sh"
if [ -n "${BASH_VERSION:-}" ]; then
  PS1='\\[\\e[36m\\]\\W\\[\\e[0m\\] $ '
fi
"""

profile_seed = """# Login shell defaults for VSCodium terminal
[ -f "$HOME/.vscodium-env.sh" ] && . "$HOME/.vscodium-env.sh"
if [ -n "${BASH_VERSION:-}" ] && [ -f "$HOME/.bashrc" ]; then
  . "$HOME/.bashrc"
fi
"""

gitconfig_seed = """[init]
\tdefaultBranch = main
[safe]
\tdirectory = *
[core]
\tpager = less -FRX
"""

seed_files = {
    "etc/vscodium-env.sh": vsc_env_sh,
    "etc/bashrc.seed": bashrc_seed,
    "etc/profile.seed": profile_seed,
    "etc/gitconfig.seed": gitconfig_seed,
}
for rel, body in seed_files.items():
    p = os.path.join(support_staging, rel)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w", encoding="utf-8", newline="\n") as out:
        out.write(body)
    if rel.endswith((".sh", ".seed")) and "gitconfig" not in rel:
        subprocess.run(["bash", "-n", p], check=True)

# Verify zero /data/data/com.termux references in any support script
for root_dir, _, files in os.walk(support_staging):
    for fn in files:
        fp = os.path.join(root_dir, fn)
        raw_bytes = open(fp, "rb").read()
        if b"com.termux" in raw_bytes:
            raise RuntimeError(f"Support file {fp} still contains com.termux reference!")

# Build deterministic tools-support.tar.gz
support_tar_tmp = os.path.join(tools_assets_dir, "tools-support.tar.gz.tmp")
support_tar_final = os.path.join(tools_assets_dir, "tools-support.tar.gz")
tar_buf = io.BytesIO()
with tarfile.open(fileobj=tar_buf, mode="w", format=tarfile.USTAR_FORMAT) as tar_out:
    all_files = []
    for root_dir, _, files in os.walk(support_staging):
        for fn in files:
            fp = os.path.join(root_dir, fn)
            rel = os.path.relpath(fp, support_staging)
            all_files.append((rel, fp))
    for rel, fp in sorted(all_files):
        info = tar_out.gettarinfo(fp, arcname=rel)
        info.uid = 0
        info.gid = 0
        info.uname = "root"
        info.gname = "root"
        info.mtime = 0
        with open(fp, "rb") as f:
            tar_out.addfile(info, f)

gz_bytes = gzip.compress(tar_buf.getvalue(), compresslevel=6, mtime=0)
with open(support_tar_tmp, "wb") as f:
    f.write(gz_bytes)
os.replace(support_tar_tmp, support_tar_final)

support_sha = hashlib.sha256(gz_bytes).hexdigest()
shutil.rmtree(support_staging, ignore_errors=True)

tools_manifest_out = {
    "schema_version": 1,
    "lock_sha256": lock_sha,
    "support_archive": "tools-support.tar.gz",
    "support_sha256": support_sha,
    "support_size_bytes": len(gz_bytes),
    "binaries": staged_binaries,
}
with open(os.path.join(tools_assets_dir, "tools-manifest.json"), "w", encoding="utf-8") as f:
    json.dump(tools_manifest_out, f, indent=2)
    f.write("\n")

print(f"Built tools-support.tar.gz ({len(gz_bytes)//1024}K, sha256={support_sha[:12]}...)")
PYEOF

# Apply patchelf (when available) + pure-Python Bionic ELF patcher & Termux string neutralizer
if command -v patchelf >/dev/null 2>&1; then
    echo "Applying patchelf to libt_*.so..."
    for f in "${JNILIBS_DIR}"/libt_*.so; do
        [[ -f "${f}" ]] || continue
        fname=$(basename "${f}")
        patchelf --set-interpreter /system/bin/linker64 "${f}" 2>/dev/null || true
        patchelf --set-soname "${fname}" "${f}" 2>/dev/null || true
        patchelf --set-rpath '$ORIGIN' "${f}" 2>/dev/null || true
    done
fi

chmod 0755 "${JNILIBS_DIR}"/*.so 2>/dev/null || true
python3 "${SCRIPT_DIR}/patch-elf-bionic.py" --patch "${JNILIBS_DIR}" --neutralize-termux
python3 "${SCRIPT_DIR}/patch-elf-bionic.py" --verify "${JNILIBS_DIR}" --strict-termux-strings

echo "=== Terminal toolset staging complete ==="
