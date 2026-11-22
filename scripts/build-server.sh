#!/usr/bin/env bash
# scripts/build-server.sh
# End-to-end Workflow 1 build script for VSCodium's web workbench + server distribution
# targeting Android arm64-v8a (Bionic) with NDK-compiled node-pty.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

VSCODIUM_REF="${1:-1.143.17232}"
NDK_VERSION_PIN="${NDK_VERSION:-27.2.12479018}"
BUILD_DIR="${REPO_ROOT}/.build-server"
mkdir -p "${BUILD_DIR}"
cd "${BUILD_DIR}"

echo "=== 1. Cloning VSCodium (${VSCODIUM_REF}) ==="
if [[ ! -d "vscodium" ]]; then
    git clone https://github.com/VSCodium/vscodium.git vscodium
fi
cd vscodium
git fetch --tags --force
git checkout "${VSCODIUM_REF}"

VSCODIUM_COMMIT=$(git rev-parse HEAD)
echo "Resolved VSCodium commit: ${VSCODIUM_COMMIT}"

export SHOULD_BUILD="yes"
export SHOULD_BUILD_REH="no"
export SHOULD_BUILD_REH_WEB="yes"
export OS_NAME="linux"
export VSCODE_ARCH="arm64"
export CI_BUILD="no"
export MAX_OLD_SPACE_SIZE=8192
export NODE_OPTIONS="--max-old-space-size=8192"

echo "=== 2. Running VSCodium get_repo ==="
bash ./get_repo.sh

MS_COMMIT=$(cat vscode/.build/version 2>/dev/null || (cd vscode && git rev-parse HEAD))
NODE_VERSION=$(tr -d ' \n\r' < vscode/.nvmrc)
echo "Resolved VS Code commit: ${MS_COMMIT}"
echo "Resolved Node version from .nvmrc: ${NODE_VERSION}"

# Ensure CI uses matching Node major or warn if different
HOST_NODE_MAJOR=$(node -v | sed -E 's/^v([0-9]+).*/\1/')
TARGET_NODE_MAJOR=$(echo "${NODE_VERSION}" | cut -d. -f1)
if [[ "${HOST_NODE_MAJOR}" != "${TARGET_NODE_MAJOR}" ]]; then
    echo "WARN: Build host Node major (${HOST_NODE_MAJOR}) differs from vscode/.nvmrc (${NODE_VERSION})"
fi

echo "=== 3. Applying Android patches (fail-closed) ==="
for patch_file in "${REPO_ROOT}"/android-patches/*.patch; do
    if [[ -f "${patch_file}" ]]; then
        echo "Applying $(basename "${patch_file}")..."
        (
            cd vscode
            patch -p1 -N --dry-run --silent < "${patch_file}"
            patch -p1 -N < "${patch_file}"
        )
    fi
done

echo "=== 4. Preparing & building reh-web tree ==="
bash ./prepare_vscode.sh
cd vscode
npm run gulp "vscode-reh-web-linux-arm64-min-packing"

REH_WEB_DIR="../vscode-reh-web-linux-arm64"
if [[ ! -d "${REH_WEB_DIR}" ]]; then
    REH_WEB_DIR=$(find .. -maxdepth 2 -type d -name "*reh-web-linux-arm64*" | head -n 1)
fi
REH_WEB_DIR="$(cd "${REH_WEB_DIR}" && pwd)"
echo "Output tree located at: ${REH_WEB_DIR}"

echo "=== 5. Purging host glibc ELFs & rebuilding Bionic node-pty ==="
find "${REH_WEB_DIR}" -type f -exec sh -c 'file "$1" | grep -q "ELF" && echo "Removing glibc ELF: $1" && rm -f "$1"' _ {} \;

bash "${SCRIPT_DIR}/build-node-pty.sh" "${REH_WEB_DIR}" "${NODE_VERSION}"

# Patch @vscode/ripgrep-universal (or @vscode/ripgrep) to prefer 'librg.so' / 'rg' in PATH
RG_UNIVERSAL_JS="${REH_WEB_DIR}/node_modules/@vscode/ripgrep-universal/lib/index.js"
if [[ -f "${RG_UNIVERSAL_JS}" ]]; then
    python3 - "${RG_UNIVERSAL_JS}" << 'PYEOF'
import sys, pathlib
p = pathlib.Path(sys.argv[1])
src = p.read_text(encoding='utf-8')
if 'VSCODIUM_ANDROID_RG' not in src:
    addition = """
import fs from 'node:fs';
// VSCODIUM_ANDROID_RG: prefer nativeLibraryDir binary on Android (execve permitted)
function findAndroidRg() {
    for (const dir of (process.env.PATH || '').split(':')) {
        for (const name of ['rg', 'librg.so']) {
            const candidate = path.join(dir, name);
            if (fs.existsSync(candidate)) return candidate;
        }
    }
    return null;
}
"""
    src = src.replace("import path from 'node:path';", "import path from 'node:path';\n" + addition, 1)
    src = src.replace("export const rgPath = binPathFor(", "export const rgPath = findAndroidRg() || binPathFor(", 1)
    p.write_text(src, encoding='utf-8')
    print(f"Patched ripgrep resolver: {p}")
PYEOF
fi

echo "=== 6. Packaging deterministic server tarball ==="
DIST_DIR="${REPO_ROOT}/dist"
mkdir -p "${DIST_DIR}"

TARBALL_NAME="vscodium-reh-web-linux-arm64-${VSCODIUM_REF}.tar.gz"
OUTPUT_TARBALL="${DIST_DIR}/${TARBALL_NAME}"

SOURCE_DATE_EPOCH=$(git log -1 --format=%ct)
export SOURCE_DATE_EPOCH

rm -rf "${REH_WEB_DIR}/bin"
tar --sort=name --owner=0 --group=0 --numeric-owner --mtime=@"${SOURCE_DATE_EPOCH}" -czf "${OUTPUT_TARBALL}" -C "${REH_WEB_DIR}" .

SHA256_HASH=$(sha256sum "${OUTPUT_TARBALL}" | awk '{print $1}')
SIZE_BYTES=$(stat -c%s "${OUTPUT_TARBALL}" 2>/dev/null || stat -f%z "${OUTPUT_TARBALL}")
FILE_COUNT=$(tar -tzf "${OUTPUT_TARBALL}" | wc -l)

echo "=== 7. Emitting server-manifest.json ==="
MANIFEST_FILE="${DIST_DIR}/server-manifest.json"
cat << EOF > "${MANIFEST_FILE}"
{
  "vscodium_tag": "${VSCODIUM_REF}",
  "vscodium_sha": "${VSCODIUM_COMMIT}",
  "ms_commit": "${MS_COMMIT}",
  "node_version": "${NODE_VERSION}",
  "ndk_version": "${NDK_VERSION_PIN}",
  "asset_name": "${TARBALL_NAME}",
  "sha256": "${SHA256_HASH}",
  "size_bytes": ${SIZE_BYTES},
  "file_count": ${FILE_COUNT},
  "built_at": "$(date -u +"%Y-%m-%dT%H:%M:%SZ")"
}
EOF

echo "${SHA256_HASH}  ${TARBALL_NAME}" > "${DIST_DIR}/${TARBALL_NAME}.sha256"
cp "${MANIFEST_FILE}" "${REPO_ROOT}/server-manifest.lock"

echo "=== Build finished successfully ==="
echo "Artifact: ${OUTPUT_TARBALL} (${SIZE_BYTES} bytes, files: ${FILE_COUNT}, SHA256: ${SHA256_HASH})"
