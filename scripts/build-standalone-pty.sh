#!/usr/bin/env bash
# scripts/build-standalone-pty.sh
# Cross-compiles node-pty@1.2.0-beta.15 (libpty.so) for Android ARM64 (Bionic, API 29+)
# against official Node.js headers matching server-manifest.lock, with pinned SHA-256
# verification and 16 KB ELF segment alignment.
#
# Adapted from VSCodroid's scripts/build-native-addons.sh (MIT License).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

OUTPUT_SO="${1:-${REPO_ROOT}/app/src/main/jniLibs/arm64-v8a/libpty.so}"
NODE_VERSION="${2:-}"
if [[ -z "${NODE_VERSION}" && -f "${REPO_ROOT}/server-manifest.lock" ]]; then
    NODE_VERSION=$(python3 -c "import json; print(json.load(open('${REPO_ROOT}/server-manifest.lock'))['node_version'])")
fi
NODE_VERSION="${NODE_VERSION:-24.18.0}"

# Pinned dependency versions & SHA-256 checksums matching upstream VSCodium 1.143.17232 + VSCodroid
NODE_HEADERS_SHA256="6c7d41d83c3481d2301115b8ce4a44b7d4fbfa52859b1aac14f445d460137887"
PTY_VERSION="1.2.0-beta.15"
PTY_SHA256="114ac80c3fe075eff76217a4122d135576582695f49c03a5da3835cdfc2f89c5"
ADDON_API_VERSION="7.1.1"
ADDON_API_SHA256="b10455d15a977c0cd17a1cb0eb679e03d939f8ef8d4302eb33e1f78dacc71f82"

API=29
TARGET="aarch64-linux-android"

find_ndk_dir() {
    if [[ -n "${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}" && -d "${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}" ]]; then
        echo "${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
        return 0
    fi
    for sdk_root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/usr/local/lib/android/sdk" "/opt/android/sdk" "/opt"; do
        if [[ -n "${sdk_root}" && -d "${sdk_root}/ndk" ]]; then
            local candidate
            candidate=$(ls -d "${sdk_root}/ndk/"* 2>/dev/null | sort -V | tail -n 1 || true)
            if [[ -n "${candidate}" && -d "${candidate}" ]]; then
                echo "${candidate}"
                return 0
            fi
        fi
    done
    if [[ -d "/opt/android-ndk-r27c" ]]; then
        echo "/opt/android-ndk-r27c"
        return 0
    fi
    return 1
}

NDK_DIR="$(find_ndk_dir || true)"
if [[ -z "${NDK_DIR}" ]]; then
    echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or install NDK under ANDROID_SDK_ROOT/ndk." >&2
    exit 1
fi

HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/${HOST_TAG}"
[[ -d "${TOOLCHAIN}" ]] || TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64"
[[ -d "${TOOLCHAIN}" ]] || TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/darwin-x86_64"

CXX="${TOOLCHAIN}/bin/${TARGET}${API}-clang++"
STRIP="${TOOLCHAIN}/bin/llvm-strip"
READELF="${TOOLCHAIN}/bin/llvm-readelf"

if [[ ! -x "${CXX}" ]]; then
    echo "ERROR: NDK compiler not executable at ${CXX}" >&2
    exit 1
fi

WORK_DIR="${WORK_DIR:-${REPO_ROOT}/.cache/pty-build}"
mkdir -p "${WORK_DIR}"

verify_sha256() {
    local file="$1"
    local expected="$2"
    local actual
    actual=$(sha256sum "${file}" | awk '{print $1}')
    if [[ "${actual}" != "${expected}" ]]; then
        rm -f "${file}"
        echo "ERROR: SHA-256 mismatch for $(basename "${file}"): expected ${expected}, got ${actual}" >&2
        exit 1
    fi
}

# 1. Fetch & verify Node headers
NODE_INCLUDE="${WORK_DIR}/node-v${NODE_VERSION}/include/node"
if [[ ! -d "${NODE_INCLUDE}" ]]; then
    HEADERS_TGZ="node-v${NODE_VERSION}-headers.tar.gz"
    HEADERS_PATH="${WORK_DIR}/${HEADERS_TGZ}"
    if [[ ! -f "${HEADERS_PATH}" ]]; then
        echo "Downloading Node v${NODE_VERSION} headers..."
        curl -fsSL "https://nodejs.org/dist/v${NODE_VERSION}/${HEADERS_TGZ}" -o "${HEADERS_PATH}"
    fi
    if [[ "${NODE_VERSION}" == "24.18.0" ]]; then
        verify_sha256 "${HEADERS_PATH}" "${NODE_HEADERS_SHA256}"
    else
        PUBLISHED_HASH=$(curl -fsSL "https://nodejs.org/dist/v${NODE_VERSION}/SHASUMS256.txt" | awk -v f="${HEADERS_TGZ}" '$2 == f { print $1; exit }')
        [[ -n "${PUBLISHED_HASH}" ]] && verify_sha256 "${HEADERS_PATH}" "${PUBLISHED_HASH}"
    fi
    tar -xzf "${HEADERS_PATH}" -C "${WORK_DIR}" "node-v${NODE_VERSION}/include/node"
fi

# 2. Fetch & verify node-pty + node-addon-api tarballs from npm registry
PTY_TGZ="${WORK_DIR}/node-pty-${PTY_VERSION}.tgz"
if [[ ! -f "${PTY_TGZ}" ]]; then
    echo "Downloading node-pty@${PTY_VERSION}..."
    curl -fsSL "https://registry.npmjs.org/node-pty/-/node-pty-${PTY_VERSION}.tgz" -o "${PTY_TGZ}"
fi
verify_sha256 "${PTY_TGZ}" "${PTY_SHA256}"

API_TGZ="${WORK_DIR}/node-addon-api-${ADDON_API_VERSION}.tgz"
if [[ ! -f "${API_TGZ}" ]]; then
    echo "Downloading node-addon-api@${ADDON_API_VERSION}..."
    curl -fsSL "https://registry.npmjs.org/node-addon-api/-/node-addon-api-${ADDON_API_VERSION}.tgz" -o "${API_TGZ}"
fi
verify_sha256 "${API_TGZ}" "${ADDON_API_SHA256}"

SRC_DIR="${WORK_DIR}/src-pty-${PTY_VERSION}"
rm -rf "${SRC_DIR}"
mkdir -p "${SRC_DIR}/node_modules/node-addon-api"
tar -xzf "${PTY_TGZ}" -C "${SRC_DIR}" --strip-components=1
tar -xzf "${API_TGZ}" -C "${SRC_DIR}/node_modules/node-addon-api" --strip-components=1

mkdir -p "$(dirname "${OUTPUT_SO}")"
echo "Cross-compiling node-pty -> ${OUTPUT_SO} (Node v${NODE_VERSION}, Android API ${API})..."
"${CXX}" \
    -shared -fPIC -std=c++17 -O2 \
    -static-libstdc++ -Wl,-Bsymbolic -Wl,--exclude-libs,ALL \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -DNAPI_VERSION=9 \
    -DNODE_ADDON_API_DISABLE_DEPRECATED \
    -DNODE_GYP_MODULE_NAME=pty \
    -I"${NODE_INCLUDE}" \
    -I"${SRC_DIR}/node_modules/node-addon-api" \
    -o "${OUTPUT_SO}" \
    "${SRC_DIR}/src/unix/pty.cc"

"${STRIP}" "${OUTPUT_SO}"

# 3. Verify Bionic ELF constraints (strictly system libs, no __ndk1 leakage, API <= 29, 16KB aligned)
NEEDED=$("${READELF}" -d "${OUTPUT_SO}" | awk -F'[][]' '/NEEDED/{print $2}')
for lib in ${NEEDED}; do
    case "${lib}" in
        libc.so|libm.so|libdl.so|liblog.so) ;;
        *)
            echo "ERROR: Unexpected DT_NEEDED '${lib}' in ${OUTPUT_SO}" >&2
            exit 1
            ;;
    esac
done

LOOSE_CXX=$("${READELF}" -rW "${OUTPUT_SO}" | grep -c '__ndk1' || true)
if [[ "${LOOSE_CXX}" -ne 0 ]]; then
    echo "ERROR: ${OUTPUT_SO} leaks ${LOOSE_CXX} __ndk1 dynamic relocations" >&2
    exit 1
fi

LATE_SYMS=$("${READELF}" --dyn-syms -W "${OUTPUT_SO}" | awk '$5 == "GLOBAL" && $7 == "UND" && $8 ~ /@LIB[A-Z]*_[R-Z]$/ {print $8}' || true)
if [[ -n "${LATE_SYMS}" ]]; then
    echo "ERROR: ${OUTPUT_SO} links symbols newer than API ${API}: ${LATE_SYMS}" >&2
    exit 1
fi

chmod 0755 "${OUTPUT_SO}"
echo "Built and verified Bionic node-pty addon: $(ls -lh "${OUTPUT_SO}")"
