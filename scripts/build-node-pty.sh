#!/usr/bin/env bash
# scripts/build-node-pty.sh
# Cross-compiles node-pty (pty.node) for Android ARM64 (Bionic, API 29+) using
# Android NDK clang++ and official Node headers matching the target server tree.
#
# Adapted from VSCodroid's scripts/build-native-addons.sh (MIT License).
set -euo pipefail

OUTPUT_ROOT="${1:?Usage: build-node-pty.sh <server_tree_dir> [node_version]}"
NODE_VERSION="${2:-24.18.0}"
API=29
TARGET="aarch64-linux-android"

if [ -n "${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}" ]; then
    NDK_DIR="${ANDROID_NDK_HOME:-$ANDROID_NDK_ROOT}"
elif [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    NDK_DIR="$(ls -d "$ANDROID_HOME/ndk/"* 2>/dev/null | sort -V | tail -1)"
elif [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -d "$ANDROID_SDK_ROOT/ndk" ]; then
    NDK_DIR="$(ls -d "$ANDROID_SDK_ROOT/ndk/"* 2>/dev/null | sort -V | tail -1)"
else
    echo "ERROR: Cannot find Android NDK. Set ANDROID_NDK_HOME or install SDK NDK." >&2
    exit 1
fi
[ -d "$NDK_DIR" ] || { echo "ERROR: NDK directory does not exist: $NDK_DIR" >&2; exit 1; }

HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG"
[ -d "$TOOLCHAIN" ] || TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64"
[ -d "$TOOLCHAIN" ] || TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/darwin-x86_64"

CXX="$TOOLCHAIN/bin/${TARGET}${API}-clang++"
STRIP="$TOOLCHAIN/bin/llvm-strip"
READELF="$TOOLCHAIN/bin/llvm-readelf"

[ -x "$CXX" ] || { echo "ERROR: NDK compiler not found at $CXX" >&2; exit 1; }

PTY_PKG_DIR="$OUTPUT_ROOT/node_modules/node-pty"
if [ ! -f "$PTY_PKG_DIR/src/unix/pty.cc" ]; then
    echo "ERROR: node-pty C++ sources not found under $PTY_PKG_DIR" >&2
    exit 1
fi

ADDON_API_DIR="$PTY_PKG_DIR/node_modules/node-addon-api"
if [ ! -d "$ADDON_API_DIR" ] && [ -d "$OUTPUT_ROOT/node_modules/node-addon-api" ]; then
    ADDON_API_DIR="$OUTPUT_ROOT/node_modules/node-addon-api"
fi
if [ ! -f "$ADDON_API_DIR/napi.h" ]; then
    echo "ERROR: node-addon-api headers (napi.h) not found in node-pty or root node_modules." >&2
    exit 1
fi

WORK_DIR="${WORK_DIR:-$(dirname "$OUTPUT_ROOT")/.node-pty-build}"
mkdir -p "$WORK_DIR"
NODE_INCLUDE="$WORK_DIR/node-v${NODE_VERSION}/include/node"
if [ ! -d "$NODE_INCLUDE" ]; then
    HEADERS_TARBALL="node-v${NODE_VERSION}-headers.tar.gz"
    HEADERS_PATH="$WORK_DIR/$HEADERS_TARBALL"
    echo "Downloading Node v${NODE_VERSION} headers for node-pty ABI compilation..."
    curl -fsSL "https://nodejs.org/dist/v${NODE_VERSION}/${HEADERS_TARBALL}" -o "$HEADERS_PATH"
    SHASUMS=$(curl -fsSL "https://nodejs.org/dist/v${NODE_VERSION}/SHASUMS256.txt" \
        | awk -v f="$HEADERS_TARBALL" '$2 == f { print $1; exit }')
    ACTUAL=$(sha256sum "$HEADERS_PATH" | awk '{print $1}')
    if [ -n "$SHASUMS" ] && [ "$ACTUAL" != "$SHASUMS" ]; then
        rm -f "$HEADERS_PATH"
        echo "ERROR: Node headers SHA256 mismatch ($ACTUAL != $SHASUMS)" >&2
        exit 1
    fi
    tar -xzf "$HEADERS_PATH" -C "$WORK_DIR" "node-v${NODE_VERSION}/include/node"
fi

OUT_NODE="$PTY_PKG_DIR/build/Release/pty.node"
mkdir -p "$(dirname "$OUT_NODE")"

echo "Cross-compiling node-pty -> $OUT_NODE (Node v${NODE_VERSION}, API ${API})..."
# Bionic provides forkpty() in libc (do not pass -lutil).
# -static-libstdc++ prevents libc++ ABI mismatch across Node runtime builds.
# -Wl,-z,max-page-size=16384 complies with Android 15+ 16 KB page alignment.
"$CXX" \
    -shared -fPIC -std=c++17 -O2 \
    -static-libstdc++ -Wl,-Bsymbolic -Wl,--exclude-libs,ALL \
    -Wl,-z,max-page-size=16384 \
    -DNAPI_VERSION=9 \
    -DNODE_ADDON_API_DISABLE_DEPRECATED \
    -DNODE_GYP_MODULE_NAME=pty \
    -I"$NODE_INCLUDE" \
    -I"$ADDON_API_DIR" \
    -o "$OUT_NODE" \
    "$PTY_PKG_DIR/src/unix/pty.cc"

"$STRIP" "$OUT_NODE"

echo "Verifying Bionic ELF constraints on $OUT_NODE..."
NEEDED=$("$READELF" -d "$OUT_NODE" | awk -F'[][]' '/NEEDED/{print $2}')
for lib in $NEEDED; do
    case "$lib" in
        libc.so|libm.so|libdl.so|liblog.so) ;;
        *)
            echo "ERROR: Unexpected DT_NEEDED '$lib' in pty.node" >&2
            exit 1
            ;;
    esac
done

LATE_SYMS=$("$READELF" --dyn-syms -W "$OUT_NODE" \
    | awk '$5 == "GLOBAL" && $7 == "UND" && $8 ~ /@LIB[A-Z]*_[R-Z]$/ {print $8}' || true)
if [ -n "$LATE_SYMS" ]; then
    echo "ERROR: pty.node links symbols newer than API ${API}: $LATE_SYMS" >&2
    exit 1
fi

echo "node-pty built and verified: $(ls -lh "$OUT_NODE")"
