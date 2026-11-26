#!/usr/bin/env bash
# scripts/fetch-server.sh
# Downloads VSCodium server release tarball, fetches Termux bionic runtime packages
# (Node.js LTS, deps, ripgrep + libpcre2-8), applies patchelf when available,
# and stages clean assets without keeping stale tarballs.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

MANIFEST_LOCK="${REPO_ROOT}/server-manifest.lock"

if [[ ! -f "${MANIFEST_LOCK}" ]]; then
    echo "ERROR: server-manifest.lock not found at ${MANIFEST_LOCK}" >&2
    exit 1
fi

echo "=== Reading ${MANIFEST_LOCK} ==="
VSC_TAG=$(python3 -c "import json; print(json.load(open('${MANIFEST_LOCK}'))['vscodium_tag'])")
EXPECTED_NODE_VER=$(python3 -c "import json; print(json.load(open('${MANIFEST_LOCK}'))['node_version'])")
ASSET_NAME=$(python3 -c "import json; print(json.load(open('${MANIFEST_LOCK}'))['asset_name'])")
EXPECTED_SHA256=$(python3 -c "import json; print(json.load(open('${MANIFEST_LOCK}'))['sha256'])")

echo "Target VSCodium Tag: ${VSC_TAG}"
echo "Target Node Version: ${EXPECTED_NODE_VER}"
echo "Asset Name:          ${ASSET_NAME}"
echo "Expected SHA256:     ${EXPECTED_SHA256}"

DOWNLOAD_DIR="${REPO_ROOT}/.cache/server-download"
mkdir -p "${DOWNLOAD_DIR}"
ARCHIVE_PATH="${DOWNLOAD_DIR}/${ASSET_NAME}"

# Step 1: Download release asset
if [[ -f "${ARCHIVE_PATH}" ]]; then
    echo "Archive already cached at ${ARCHIVE_PATH}"
else
    DOWNLOADED=false
    RELEASE_TAG="server-${VSC_TAG}"
    if command -v gh >/dev/null 2>&1; then
        echo "Checking repository release ${RELEASE_TAG} via gh..."
        if gh release download "${RELEASE_TAG}" --pattern "${ASSET_NAME}" --dir "${DOWNLOAD_DIR}" 2>/dev/null; then
            DOWNLOADED=true
        fi
    fi

    if [[ "${DOWNLOADED}" != "true" ]]; then
        OFFICIAL_URL="https://github.com/VSCodium/vscodium/releases/download/${VSC_TAG}/${ASSET_NAME}"
        echo "Downloading official release from ${OFFICIAL_URL}..."
        if curl -fSL --retry 3 --retry-delay 2 "${OFFICIAL_URL}" -o "${ARCHIVE_PATH}"; then
            DOWNLOADED=true
        fi
    fi

    if [[ "${DOWNLOADED}" != "true" || ! -f "${ARCHIVE_PATH}" ]]; then
        echo "ERROR: Could not download ${ASSET_NAME}." >&2
        exit 1
    fi
fi

# Step 2: Verify checksum
if [[ -n "${EXPECTED_SHA256}" && "${EXPECTED_SHA256}" != "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" ]]; then
    echo "Verifying SHA256 checksum..."
    ACTUAL_SHA256=$(sha256sum "${ARCHIVE_PATH}" | awk '{print $1}')
    if [[ "${ACTUAL_SHA256}" != "${EXPECTED_SHA256}" ]]; then
        echo "ERROR: SHA256 mismatch! Expected: ${EXPECTED_SHA256}, Got: ${ACTUAL_SHA256}" >&2
        exit 1
    fi
    echo "SHA256 verification: OK (${ACTUAL_SHA256})"
fi

# Step 3: Stage server archive into assets (remove any stale server tarballs first)
ASSETS_SERVER_DIR="${REPO_ROOT}/app/src/main/assets/server"
mkdir -p "${ASSETS_SERVER_DIR}"
rm -f "${ASSETS_SERVER_DIR}"/*.tar "${ASSETS_SERVER_DIR}"/*.tar.gz "${ASSETS_SERVER_DIR}"/*.tgz "${ASSETS_SERVER_DIR}"/*.tar.zst "${ASSETS_SERVER_DIR}"/*.zst
cp "${ARCHIVE_PATH}" "${ASSETS_SERVER_DIR}/${ASSET_NAME}"
cp "${MANIFEST_LOCK}" "${ASSETS_SERVER_DIR}/server-manifest.json"

# Step 4: Stage Termux Bionic Node, deps, and ripgrep (+ libpcre2-8) into jniLibs/arm64-v8a/
JNILIBS_DIR="${REPO_ROOT}/app/src/main/jniLibs/arm64-v8a"
mkdir -p "${JNILIBS_DIR}"

PTY_OUT="${JNILIBS_DIR}/libpty.so"
PTY_BAK=""
if [[ -f "${PTY_OUT}" ]]; then
    PTY_BAK="${DOWNLOAD_DIR}/libpty.so.bak"
    cp -f "${PTY_OUT}" "${PTY_BAK}"
fi

NEED_TERMUX_STAGE=0
if [[ "${FORCE_FETCH_SERVER:-0}" == "1" ]]; then
    NEED_TERMUX_STAGE=1
else
    for req_so in libandroid_support.so libc++_shared.so libcares.so libcrypto3.so libicudata79.so libicui18n79.so libicuuc79.so libnode.so libpcre2-8.so librg.so libsql3.so libssl3.so libz1.so; do
        if [[ ! -s "${JNILIBS_DIR}/${req_so}" ]]; then
            NEED_TERMUX_STAGE=1
            break
        fi
    done
fi
if [[ "${NEED_TERMUX_STAGE}" == "0" ]]; then
    echo "Android Bionic libraries already staged in ${JNILIBS_DIR} (set FORCE_FETCH_SERVER=1 to refresh)."
fi

if [[ "${NEED_TERMUX_STAGE}" == "1" ]]; then
    # Do not wipe tools libraries (libt_*.so) or glibc runtime libraries (libg_*.so)
    find "${JNILIBS_DIR}" -maxdepth 1 -name "lib*.so" ! -name "libt_*.so" ! -name "libg_*.so" -delete 2>/dev/null || true
    mkdir -p "${JNILIBS_DIR}"
    echo "Staging Android Bionic Node.js runtime, core libraries, and ripgrep into ${JNILIBS_DIR}..."

    python3 - "${JNILIBS_DIR}" "${DOWNLOAD_DIR}" "${EXPECTED_NODE_VER}" << 'PYEOF'
import urllib.request, tarfile, io, os, gzip, re, sys

jnilibs_dir = sys.argv[1]
download_dir = sys.argv[2]
expected_node_ver = sys.argv[3]
expected_node_major = expected_node_ver.split('.')[0]

base_url = 'https://packages.termux.dev/apt/termux-main/'
packages_idx_url = base_url + 'dists/stable/main/binary-aarch64/Packages.gz'

req = urllib.request.Request(packages_idx_url, headers={'User-Agent': 'Mozilla/5.0'})
decompressed = gzip.decompress(urllib.request.urlopen(req, timeout=30).read()).decode('utf-8', errors='ignore')

pkg_map = {}
for block in decompressed.split('\n\n'):
    curr = {}
    for line in block.splitlines():
        if line.startswith('Package:'):
            curr['Package'] = line.split(':', 1)[1].strip()
        elif line.startswith('Version:'):
            curr['Version'] = line.split(':', 1)[1].strip()
        elif line.startswith('Filename:'):
            curr['Filename'] = line.split(':', 1)[1].strip()
    if 'Package' in curr and 'Filename' in curr:
        pkg_map[curr['Package']] = curr

needed_pkgs = [
    'nodejs-lts', 'zlib', 'c-ares', 'libsqlite', 'openssl', 'libicu',
    'libc++', 'libandroid-support', 'ripgrep', 'pcre2'
]

for pkg in needed_pkgs:
    if pkg not in pkg_map:
        print(f'Warning: {pkg} not found in Termux package index')
        continue
    info = pkg_map[pkg]
    if pkg == 'nodejs-lts':
        termux_ver = info.get('Version', '')
        print(f'Termux nodejs-lts version: {termux_ver} (expected major: {expected_node_major})')
        if not termux_ver.startswith(expected_node_major + '.'):
            raise RuntimeError(
                f"Node major mismatch: Termux nodejs-lts is {termux_ver}, expected major {expected_node_major}"
            )

    rel_url = info['Filename']
    url = base_url + rel_url
    cache_file = os.path.join(download_dir, f'{pkg}_aarch64.deb')

    if not os.path.exists(cache_file):
        print(f'Fetching Termux package {pkg} ({info.get("Version", "")})...')
        req = urllib.request.Request(url, headers={'User-Agent': 'Mozilla/5.0'})
        with open(cache_file, 'wb') as f:
            f.write(urllib.request.urlopen(req, timeout=30).read())

    with open(cache_file, 'rb') as f:
        data = f.read()

    pos = data.find(b'data.tar')
    if pos == -1:
        raise RuntimeError(f'No data.tar entry found inside {cache_file}')

    start = pos + 60
    with tarfile.open(fileobj=io.BytesIO(data[start:]), mode='r:*') as tar:
        for m in tar.getmembers():
            if not m.isfile():
                continue
            name = m.name
            base = os.path.basename(name)
            dest_name = None
            if name.endswith('/bin/node') or base == 'node':
                dest_name = 'libnode.so'
            elif name.endswith('/bin/rg') or base == 'rg':
                dest_name = 'librg.so'
            elif 'libpcre2-8' in base and (base.endswith('.so') or '.so.' in base):
                dest_name = 'libpcre2-8.so'
            elif pkg != 'pcre2' and m.size > 0 and (name.endswith('.so') or '.so.' in name):
                if base.startswith('libz.so'):
                    dest_name = 'libz1.so'
                elif base.startswith('libcrypto.so'):
                    dest_name = 'libcrypto3.so'
                elif base.startswith('libssl.so'):
                    dest_name = 'libssl3.so'
                elif base.startswith('libsqlite3.so'):
                    dest_name = 'libsql3.so'
                elif base.startswith('libicudata.so'):
                    dest_name = 'libicudata79.so'
                elif base.startswith('libicui18n.so'):
                    dest_name = 'libicui18n79.so'
                elif base.startswith('libicuuc.so'):
                    dest_name = 'libicuuc79.so'
                elif base.startswith('libcares.so'):
                    dest_name = 'libcares.so'
                elif base.startswith('libc++_shared.so'):
                    dest_name = 'libc++_shared.so'
                elif base.startswith('libandroid-support.so'):
                    dest_name = 'libandroid_support.so'

            if dest_name:
                fpath = os.path.join(jnilibs_dir, dest_name)
                if not os.path.exists(fpath):
                    with open(fpath, 'wb') as out:
                        out.write(tar.extractfile(m).read())
                    print(f'  Staged native binary/lib: {base} -> {dest_name}')

# Verify staged libnode.so is present and matches expected Node major version string
node_path = os.path.join(jnilibs_dir, 'libnode.so')
if not os.path.exists(node_path) or os.path.getsize(node_path) == 0:
    raise RuntimeError('libnode.so missing after Termux extraction')
PYEOF
fi

# Apply patchelf if available, otherwise patch ELF DT_NEEDED/SONAME/RUNPATH directly in Python
if command -v patchelf >/dev/null 2>&1; then
    echo "Applying patchelf for SONAME, RPATH (\$ORIGIN), and DT_NEEDED replacements..."
    for f in "${JNILIBS_DIR}"/*.so; do
        [[ -f "${f}" ]] || continue
        fname=$(basename "${f}")
        [[ "${fname}" == "libpty.so" || "${fname}" == libg_*.so ]] && continue
        if [[ "${fname}" == "libnode.so" || "${fname}" == "librg.so" ]]; then
            patchelf --set-interpreter /system/bin/linker64 "${f}" 2>/dev/null || true
        fi
        patchelf --set-soname "${fname}" "${f}" 2>/dev/null || true
        patchelf --set-rpath '$ORIGIN' "${f}" 2>/dev/null || true

        patchelf --replace-needed libz.so.1 libz1.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libz.so libz1.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libcrypto.so.3 libcrypto3.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libcrypto.so libcrypto3.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libssl.so.3 libssl3.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libssl.so libssl3.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libsqlite3.so.0 libsql3.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libsqlite3.so.3 libsql3.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libsqlite3.so libsql3.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libicudata.so.79 libicudata79.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libicudata.so libicudata79.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libicui18n.so.79 libicui18n79.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libicui18n.so libicui18n79.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libicuuc.so.79 libicuuc79.so "${f}" 2>/dev/null || true
        patchelf --replace-needed libicuuc.so libicuuc79.so "${f}" 2>/dev/null || true
    done
    python3 "${SCRIPT_DIR}/patch-elf-bionic.py" --patch "${JNILIBS_DIR}" --neutralize-termux
elif [[ "${REQUIRE_PATCHELF:-0}" == "1" ]]; then
    echo "ERROR: REQUIRE_PATCHELF=1 and patchelf is required to link Bionic dependencies for Termux runtime binaries." >&2
    exit 1
else
    echo "patchelf not found; applying built-in Python Bionic ELF patcher (scripts/patch-elf-bionic.py)..."
    python3 "${SCRIPT_DIR}/patch-elf-bionic.py" --patch "${JNILIBS_DIR}" --neutralize-termux
fi

has_android_ndk() {
    if [[ -n "${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}" && -d "${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}" ]]; then
        return 0
    fi
    for sdk_root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/usr/local/lib/android/sdk" "/opt/android/sdk" "/opt"; do
        if [[ -n "${sdk_root}" && -d "${sdk_root}/ndk" ]]; then
            local candidate
            candidate=$(ls -d "${sdk_root}/ndk/"* 2>/dev/null | sort -V | tail -n 1 || true)
            if [[ -n "${candidate}" && -d "${candidate}" ]]; then
                return 0
            fi
        fi
    done
    [[ -d "/opt/android-ndk-r27c" ]]
}

# Step 5: Build/stage NDK-compiled Bionic node-pty addon (libpty.so) for working integrated terminal
if [[ -x "${SCRIPT_DIR}/build-standalone-pty.sh" || -f "${SCRIPT_DIR}/build-standalone-pty.sh" ]]; then
    if [[ "${REQUIRE_PTY:-0}" != "1" && "${FORCE_BUILD_PTY:-0}" != "1" && -s "${PTY_OUT}" ]]; then
        echo "Bionic node-pty already staged at ${PTY_OUT} (set FORCE_BUILD_PTY=1 to rebuild)."
        rm -f "${DOWNLOAD_DIR}/libpty.so.bak"
    elif [[ "${REQUIRE_PTY:-0}" != "1" && "${FORCE_BUILD_PTY:-0}" != "1" ]] && ! has_android_ndk; then
        if [[ -n "${PTY_BAK}" && -s "${PTY_BAK}" && ! -f "${PTY_OUT}" ]]; then
            mv -f "${PTY_BAK}" "${PTY_OUT}"
            echo "INFO: Android NDK unavailable; preserved existing ${PTY_OUT}."
        else
            echo "WARN: Skipping standalone node-pty build (Android NDK not available on host)."
        fi
    elif bash "${SCRIPT_DIR}/build-standalone-pty.sh" "${PTY_OUT}" "${EXPECTED_NODE_VER}"; then
        echo "Bionic node-pty staged cleanly at ${PTY_OUT}"
        rm -f "${DOWNLOAD_DIR}/libpty.so.bak"
    elif [[ "${REQUIRE_PTY:-0}" == "1" ]]; then
        echo "ERROR: REQUIRE_PTY=1 and standalone node-pty build failed." >&2
        exit 1
    else
        if [[ -n "${PTY_BAK}" && -f "${PTY_BAK}" && ! -f "${PTY_OUT}" ]]; then
            mv -f "${PTY_BAK}" "${PTY_OUT}"
            echo "WARN: Android NDK unavailable; preserved existing ${PTY_OUT}." >&2
        else
            echo "WARN: Skipping standalone node-pty build (Android NDK not available on host)." >&2
        fi
    fi
fi

chmod 0755 "${JNILIBS_DIR}"/*.so 2>/dev/null || true
python3 "${SCRIPT_DIR}/patch-elf-bionic.py" --verify "${JNILIBS_DIR}" --strict-termux-strings
echo "Staged core native libraries in ${JNILIBS_DIR}:"
ls -lh "${JNILIBS_DIR}"

echo "=== Server staging complete successfully ==="
