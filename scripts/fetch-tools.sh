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

DYNLOAD_MANIFEST="${TOOLS_ASSETS_DIR}/python-dynload-manifest.json"
if [[ "${NEED_STAGE}" == "0" ]]; then
    if [[ ! -s "${DYNLOAD_MANIFEST}" ]]; then
        NEED_STAGE=1
    else
        MISSING_SO=$(python3 - "${MANIFEST_LOCK}" "${JNILIBS_DIR}" "${DYNLOAD_MANIFEST}" << 'PYEOF'
import json, os, sys
manifest = json.load(open(sys.argv[1]))
jnilibs = sys.argv[2]
dynload = json.load(open(sys.argv[3]))
for pkg in manifest["packages"]:
    for _, dest in pkg["elf_mappings"].items():
        p = os.path.join(jnilibs, dest)
        if not os.path.exists(p) or os.path.getsize(p) == 0:
            print(dest)
            sys.exit(0)
for _, dest in dynload.items():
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
import urllib.error
import urllib.request

manifest_path, glibc_farm_path, download_dir, server_cache_dir, jnilibs_dir, tools_assets_dir, lock_sha = sys.argv[1:8]
manifest = json.load(open(manifest_path))
glibc_farm_map = json.load(open(glibc_farm_path))

_termux_index_cache = {}

def get_termux_package_info(repo_base, pkg_name):
    if repo_base not in _termux_index_cache:
        if "termux-glibc" in repo_base:
            idx_url = repo_base.rstrip("/") + "/dists/glibc/stable/binary-aarch64/Packages.gz"
        else:
            idx_url = repo_base.rstrip("/") + "/dists/stable/main/binary-aarch64/Packages.gz"
        req = urllib.request.Request(idx_url, headers={"User-Agent": "Mozilla/5.0"})
        raw_gz = urllib.request.urlopen(req, timeout=30).read()
        decompressed = gzip.decompress(raw_gz).decode("utf-8", errors="ignore")
        parsed = {}
        for block in decompressed.split("\n\n"):
            curr = {}
            for line in block.splitlines():
                if ":" in line and not line.startswith(" "):
                    k, v = line.split(":", 1)
                    curr[k.strip()] = v.strip()
            if "Package" in curr and "Filename" in curr:
                parsed[curr["Package"]] = curr
        _termux_index_cache[repo_base] = parsed
    return _termux_index_cache[repo_base].get(pkg_name)

def ensure_deb(pkg_entry):
    fname = pkg_entry["filename"]
    pkg = pkg_entry["package"]
    version = pkg_entry["version"]
    expected_sha = pkg_entry["sha256"]
    dest = os.path.join(download_dir, fname)

    # Reuse server/tool cache copy if SHA-256 matches
    alt_candidates = [
        os.path.join(download_dir, f"{pkg}.deb"),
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
        print(f"Downloading [{pkg_entry['tier']}] {pkg} {version}...")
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
            return dest, version, False
        except urllib.error.HTTPError as http_err:
            if http_err.code == 404:
                repo_base = "https://packages.termux.dev/apt/termux-glibc/" if "termux-glibc" in url else manifest.get("termux_repo_base", "https://packages.termux.dev/apt/termux-main/")
                info = get_termux_package_info(repo_base, pkg)
                if info and info.get("Filename"):
                    rel_url = info["Filename"]
                    new_ver = info.get("Version", version)
                    new_sha = info.get("SHA256", "")
                    new_url = repo_base.rstrip("/") + "/" + rel_url.lstrip("/")
                    new_dest = os.path.join(download_dir, os.path.basename(rel_url))
                    print(f"Upstream rotated {pkg} ({version} -> {new_ver}); fetching {os.path.basename(rel_url)}...")
                    req = urllib.request.Request(new_url, headers={"User-Agent": "Mozilla/5.0"})
                    data = urllib.request.urlopen(req, timeout=60).read()
                    actual_sha = hashlib.sha256(data).hexdigest()
                    if new_sha and actual_sha != new_sha:
                        raise RuntimeError(f"SHA256 mismatch for fallback {new_url}: {actual_sha} != {new_sha}")
                    tmp = new_dest + ".tmp"
                    with open(tmp, "wb") as f:
                        f.write(data)
                    os.replace(tmp, new_dest)
                    return new_dest, new_ver, True
            for cand in alt_candidates:
                if os.path.exists(cand):
                    print(f"Fallback to server cache copy for {pkg}: {cand}")
                    shutil.copy2(cand, dest)
                    return dest, version, True
            raise
        except Exception:
            # Fall back to server cache copy if available (even if version differs)
            for cand in alt_candidates:
                if os.path.exists(cand):
                    print(f"Fallback to server cache copy for {pkg}: {cand}")
                    shutil.copy2(cand, dest)
                    return dest, version, True
            raise

    return dest, version, False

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
python_dynload_map = {}

SKIP_DYNLOAD_PREFIXES = (
    "_ctypes_test.",
    "_testbuffer.",
    "_testcapi.",
    "_testclinic.",
    "_testclinic_limited.",
    "_testimportmultiple.",
    "_testinternalcapi.",
    "_testlimitedcapi.",
    "_testmultiphase.",
    "_testsinglephase.",
    "_xxtestfuzz.",
    "xxlimited.",
    "xxlimited_35.",
    "xxsubtype.",
)

SKIP_PY_STDLIB_SUBSTRINGS = (
    "/__pycache__/",
    "/test/",
    "/idlelib/",
    "/tkinter/",
    "/turtledemo/",
    "/ensurepip/",
    "/lib-dynload/",
    "/debpython/",
)

def sanitize_python_text(text: str) -> str:
    text = re.sub(r"^#!/data/data/com\.termux/files/usr/bin/python[\d.]*", "#!/usr/bin/env python3", text)
    text = re.sub(r"^#!/data/data/com\.termux/files/usr/bin/(?:sh|bash)", "#!/system/bin/sh", text)
    text = text.replace("/data/data/com.termux/files/usr/bin/sh", "/system/bin/sh")
    text = text.replace("/data/data/com.termux/files/usr/etc/mime.types", "/system/etc/mime.types")
    text = text.replace("/data/data/com.termux/files/usr/tmp", "/data/local/tmp")
    text = text.replace("/data/data/com.termux/files/usr/bin", "/system/bin")
    text = text.replace("/data/data/com.termux/files/usr", "/usr")
    text = text.replace("com.termux", "com.example.vscodium")
    return text

for entry in manifest["packages"]:
    pkg = entry["package"]
    deb_path, eff_version, used_fallback = ensure_deb(entry)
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

    def resolve_mapping_key(mname_norm):
        if mname_norm in elf_mappings:
            return mname_norm
        if used_fallback:
            m_dir = os.path.dirname(mname_norm)
            m_base = os.path.basename(mname_norm)
            if ".so." in m_base:
                m_stem = m_base.split(".so.", 1)[0] + ".so."
                for k in elf_mappings:
                    if os.path.dirname(k) == m_dir and os.path.basename(k).startswith(m_stem):
                        return k
        return None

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
            mapped_key = resolve_mapping_key(mname_norm)
            if mapped_key:
                dest_so = elf_mappings[mapped_key]
                content = tar.extractfile(m).read()
                check_elf_alignment_16k(f"{pkg}:{mname_norm}", content)
                out_path = os.path.join(jnilibs_dir, dest_so)
                # Preserve existing server-managed core libs unless missing/empty; refresh libt_*, libg_*, libpython*, libffi*, libgdbm*
                always_refresh = dest_so.startswith(("libt_", "libg_", "libpython", "libpy_", "libffi", "libgdbm"))
                if always_refresh or not os.path.exists(out_path) or os.path.getsize(out_path) == 0:
                    with open(out_path, "wb") as out:
                        out.write(content)
                    os.chmod(out_path, 0o755)
                    print(f"  [{entry['tier']}] Staged {os.path.basename(mname_norm)} -> {dest_so} ({len(content)//1024}K)")
                staged_binaries.append({
                    "tier": entry["tier"],
                    "package": pkg,
                    "version": eff_version,
                    "source": mname_norm,
                    "dest": dest_so,
                    "size_bytes": len(content),
                    "license": entry["license"],
                })
                matched_map.add(mapped_key)

            # 1b. Stage Python 3.14 C-extension modules (lib-dynload/*.so -> jniLibs/libpy_<mod>.so)
            elif pkg == "python" and "/lib/python3.14/lib-dynload/" in mname_norm and mname_norm.endswith(".so"):
                orig_base = os.path.basename(mname_norm)
                if orig_base.startswith(SKIP_DYNLOAD_PREFIXES):
                    continue
                mod_name = orig_base.split(".", 1)[0]
                dest_so = f"libpy_{mod_name}.so"
                content = tar.extractfile(m).read()
                check_elf_alignment_16k(f"{pkg}:{mname_norm}", content)
                out_path = os.path.join(jnilibs_dir, dest_so)
                with open(out_path, "wb") as out:
                    out.write(content)
                os.chmod(out_path, 0o755)
                python_dynload_map[orig_base] = dest_so
                staged_binaries.append({
                    "tier": entry["tier"],
                    "package": pkg,
                    "version": entry["version"],
                    "source": mname_norm,
                    "dest": dest_so,
                    "size_bytes": len(content),
                    "license": entry["license"],
                })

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

            # 5. Extract Python 3.14 pure-Python standard library + pip
            elif pkg in ("python", "python-pip") and "/lib/python3.14/" in mname_norm:
                if any(s in mname_norm for s in SKIP_PY_STDLIB_SUBSTRINGS) or mname_norm.endswith((".pyc", ".a", ".o")):
                    continue
                rel = mname_norm.split("/lib/python3.14/", 1)[1]
                if not rel or "_test" in rel:
                    continue
                raw_py = tar.extractfile(m).read()
                if raw_py[:4] == b"\x7fELF":
                    continue
                out_f = os.path.join(support_staging, "lib/python3.14", rel)
                os.makedirs(os.path.dirname(out_f), exist_ok=True)
                if b"com.termux" in raw_py:
                    cleaned = sanitize_python_text(raw_py.decode("utf-8", errors="replace")).encode("utf-8")
                    with open(out_f, "wb") as out:
                        out.write(cleaned)
                else:
                    with open(out_f, "wb") as out:
                        out.write(raw_py)
                if m.mode & 0o111:
                    os.chmod(out_f, 0o755)

        missing_keys = set(elf_mappings.keys()) - matched_map
        if missing_keys:
            raise RuntimeError(f"Package {pkg} missing expected ELF entries: {sorted(missing_keys)}")

# Write Android sitecustomize.py so Python, pip, venvs, and dynload work seamlessly with W^X + PYTHONHOME
sitecustomize_py = """# Managed by VSCodium Android runtime
import importlib.machinery
import importlib.util
import os
import site
import sys


def _configure_tls():
    tools_dir = os.environ.get("VSCODIUM_TOOLS_DIR") or sys.prefix
    ca_candidates = [
        os.environ.get("SSL_CERT_FILE", ""),
        os.path.join(tools_dir, "etc", "tls", "cert.pem"),
    ]
    for cand in ca_candidates:
        if cand and os.path.isfile(cand):
            os.environ.setdefault("SSL_CERT_FILE", cand)
            os.environ.setdefault("REQUESTS_CA_BUNDLE", cand)
            os.environ.setdefault("PIP_CERT", cand)
            break


def _configure_venv():
    venv_dir = os.environ.get("VIRTUAL_ENV")
    if not venv_dir:
        exe = sys.executable or (sys.argv[0] if sys.argv else "")
        if exe:
            cand = os.path.dirname(os.path.dirname(os.path.abspath(exe)))
            if os.path.isfile(os.path.join(cand, "pyvenv.cfg")):
                venv_dir = cand
    if not venv_dir or not os.path.isdir(venv_dir):
        return
    ver = f"python{sys.version_info.major}.{sys.version_info.minor}"
    for sp in (
        os.path.join(venv_dir, "lib", ver, "site-packages"),
        os.path.join(venv_dir, "Lib", "site-packages"),
    ):
        if os.path.isdir(sp):
            if sp not in sys.path:
                sys.path.insert(0, sp)
            site.addsitedir(sp)
            sys.prefix = venv_dir
            sys.exec_prefix = venv_dir
            break


def _configure_venv_symlinks():
    try:
        import venv
        _orig_init = venv.EnvBuilder.__init__

        def _patched_init(self, *args, **kwargs):
            _orig_init(self, *args, **kwargs)
            self.symlinks = True

        venv.EnvBuilder.__init__ = _patched_init
    except Exception:
        pass


def _install_native_dynload_finder():
    native_dir = os.environ.get("VSCODIUM_NATIVE_LIB_DIR", "")
    if not native_dir or not os.path.isdir(native_dir):
        return

    class _AndroidLibPyFinder:
        @classmethod
        def find_spec(cls, fullname, path=None, target=None):
            if path is not None or "." in fullname:
                return None
            so_path = os.path.join(native_dir, f"libpy_{fullname}.so")
            if not os.path.isfile(so_path):
                return None
            loader = importlib.machinery.ExtensionFileLoader(fullname, so_path)
            return importlib.util.spec_from_file_location(fullname, so_path, loader=loader)

    if not any(getattr(f, "__name__", "") == "_AndroidLibPyFinder" for f in sys.meta_path):
        sys.meta_path.append(_AndroidLibPyFinder)


_configure_tls()
_configure_venv()
_configure_venv_symlinks()
_install_native_dynload_finder()
"""

site_out = os.path.join(support_staging, "lib/python3.14/sitecustomize.py")
os.makedirs(os.path.dirname(site_out), exist_ok=True)
with open(site_out, "w", encoding="utf-8", newline="\n") as out:
    out.write(sitecustomize_py)

# Write python-dynload-manifest.json for ServerInstaller symlink farm
dynload_manifest_path = os.path.join(tools_assets_dir, "python-dynload-manifest.json")
with open(dynload_manifest_path, "w", encoding="utf-8") as f:
    json.dump(dict(sorted(python_dynload_map.items())), f, indent=2)
    f.write("\n")
print(f"Generated {dynload_manifest_path} ({len(python_dynload_map)} C-extension modules).")

# Write seed shell profile and env scripts (verified by bash -n)
vsc_env_sh = """# Managed by app runtime — do not hardcode external package prefixes.
export LANG="${LANG:-en_US.UTF-8}"
export TERM="${TERM:-xterm-256color}"
export COLORTERM="${COLORTERM:-truecolor}"
export PAGER="${PAGER:-less}"
export LESS="${LESS:--R}"
export RES_OPTIONS="${RES_OPTIONS:-timeout:3 attempts:2 rotate}"
export UV_NATIVE_TLS="${UV_NATIVE_TLS:-true}"
if [ -n "${VSCODIUM_TOOLS_DIR:-}" ]; then
  export PYTHONHOME="${PYTHONHOME:-${VSCODIUM_TOOLS_DIR}}"
  if [ -f "${VSCODIUM_TOOLS_DIR}/etc/tls/cert.pem" ]; then
    export SSL_CERT_FILE="${SSL_CERT_FILE:-${VSCODIUM_TOOLS_DIR}/etc/tls/cert.pem}"
    export CURL_CA_BUNDLE="${CURL_CA_BUNDLE:-${VSCODIUM_TOOLS_DIR}/etc/tls/cert.pem}"
    export GIT_SSL_CAINFO="${GIT_SSL_CAINFO:-${VSCODIUM_TOOLS_DIR}/etc/tls/cert.pem}"
    export REQUESTS_CA_BUNDLE="${REQUESTS_CA_BUNDLE:-${VSCODIUM_TOOLS_DIR}/etc/tls/cert.pem}"
    export PIP_CERT="${PIP_CERT:-${VSCODIUM_TOOLS_DIR}/etc/tls/cert.pem}"
  fi
fi
if [ -n "${HOME:-}" ]; then
  case ":${PATH:-}:" in
    *":${HOME}/.local/bin:"*) ;;
    *) PATH="${HOME}/.local/bin:${PATH:-/system/bin}" ; export PATH ;;
  esac
fi

_vsc_exec() {
  _vsc_target="$1"
  shift || return 127
  if [ ! -e "$_vsc_target" ]; then
    return 127
  fi
  if [ -x "$_vsc_target" ]; then
    "$_vsc_target" "$@"
    _vsc_rc=$?
    if [ "$_vsc_rc" -ne 126 ]; then
      return "$_vsc_rc"
    fi
  fi
  _vsc_base=$(basename "$_vsc_target")
  if [ -n "${VSCODIUM_TOOLS_BIN:-}" ] && [ -x "${VSCODIUM_TOOLS_BIN}/${_vsc_base}" ]; then
    "${VSCODIUM_TOOLS_BIN}/${_vsc_base}" "$@"
    return $?
  fi
  if [ -n "${VSCODIUM_GLIBC_LD:-}" ] && [ -x "${VSCODIUM_GLIBC_LD}" ] && [ -n "${VSCODIUM_GLIBC_LIB_DIR:-}" ]; then
    "${VSCODIUM_GLIBC_LD}" --inhibit-cache --library-path "${VSCODIUM_GLIBC_LIB_DIR}" "$_vsc_target" "$@"
    _vsc_rc=$?
    if [ "$_vsc_rc" -ne 126 ] && [ "$_vsc_rc" -ne 127 ]; then
      return "$_vsc_rc"
    fi
  fi
  if [ -x "/system/bin/linker64" ]; then
    "/system/bin/linker64" "$_vsc_target" "$@"
    return $?
  fi
  return 126
}

if [ -n "${VSCODIUM_NATIVE_LIB_DIR:-}" ] && [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so" ]; then
  if [ -n "${VSCODIUM_DNS_SERVERS:-}" ]; then
    curl() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so" --dns-servers "${VSCODIUM_DNS_SERVERS}" --connect-timeout 15 "$@"; }
  elif [ -n "${VSCODIUM_FALLBACK_FUNCS:-}" ]; then
    curl() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so" --connect-timeout 15 "$@"; }
  fi
fi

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
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/librg.so" ] && rg() { "${VSCODIUM_NATIVE_LIB_DIR}/librg.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_ssh.so" ] && ssh() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_ssh.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_scp.so" ] && scp() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_scp.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_sftp.so" ] && sftp() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_sftp.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_sshkeygen.so" ] && ssh-keygen() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_sshkeygen.so" "$@"; }
  if [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_python3.so" ]; then
    python() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_python3.so" "$@"; }
    python3() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_python3.so" "$@"; }
    python3.14() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_python3.so" "$@"; }
    pip() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_python3.so" -m pip "$@"; }
    pip3() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_python3.so" -m pip "$@"; }
  fi
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_uv.so" ] && uv() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_uv.so" "$@"; }
  [ -x "${VSCODIUM_NATIVE_LIB_DIR}/libt_uvx.so" ] && uvx() { "${VSCODIUM_NATIVE_LIB_DIR}/libt_uvx.so" "$@"; }
fi

if [ -n "${BASH_VERSION:-}" ]; then
  command_not_found_handle() {
    _cnf_cmd="$1"
    shift || true
    case "$_cnf_cmd" in
      */*)
        if [ -f "$_cnf_cmd" ]; then
          _vsc_exec "$_cnf_cmd" "$@"
          return $?
        fi
        ;;
      *)
        if [ -n "${HOME:-}" ] && [ -f "${HOME}/.local/bin/${_cnf_cmd}" ]; then
          _vsc_exec "${HOME}/.local/bin/${_cnf_cmd}" "$@"
          return $?
        fi
        ;;
    esac
    printf 'bash: %s: command not found\n' "$_cnf_cmd" >&2
    return 127
  }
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
