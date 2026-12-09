#!/usr/bin/env bash
# scripts/verify-apk.sh
# Verifies generated APK for:
# 1. ABI containment: Only arm64-v8a native libraries present (no non-arm64).
# 2. All files in lib/arm64-v8a match lib*.so.
# 3. readelf -d checks: Every DT_NEEDED entry must be present as a lib*.so in jniLibs or be a system library (libc, libm, libdl, liblog, libstdc++).
# 4. 4-byte zipalign check.
set -euo pipefail

APK_PATH="${1:-}"

if [[ -z "${APK_PATH}" ]]; then
    APK_PATH=$(find app/build/outputs/apk/ -name "*.apk" | head -n 1)
fi

if [[ -z "${APK_PATH}" || ! -f "${APK_PATH}" ]]; then
    echo "ERROR: APK file not found at '${APK_PATH}'" >&2
    exit 1
fi

echo "=== Verifying APK: ${APK_PATH} ==="

WORK_DIR=$(mktemp -d)
trap 'rm -rf "${WORK_DIR}"' EXIT

# 1. ZIP archive integrity and foreign desktop binary check
echo "--- Verifying ZIP archive CRCs and excluding desktop binaries ---"
unzip -tq "${APK_PATH}"
FOREIGN_BINS=$(unzip -Z1 "${APK_PATH}" | grep -E '^(win|darwin|linux|freebsd|aix)/|\.(dll|dylib|exe)$' || true)
if [[ -n "${FOREIGN_BINS}" ]]; then
    echo "FAIL: Found foreign desktop binaries packaged in APK:" >&2
    echo "${FOREIGN_BINS}" >&2
    exit 1
fi

# 2. Unzip list for arm64-v8a
echo "--- unzip -l app-debug.apk | grep 'lib/arm64-v8a' ---"
unzip -l "${APK_PATH}" | grep 'lib/arm64-v8a' || true

# Check for non-arm64 ABIs
OTHER_ABIS=$(unzip -Z1 "${APK_PATH}" | grep -E '^lib/' | grep -v '^lib/arm64-v8a/' || true)
if [[ -n "${OTHER_ABIS}" ]]; then
    echo "FAIL: Found non-arm64 native libraries in APK:" >&2
    echo "${OTHER_ABIS}" >&2
    exit 1
fi

# Extract native libs
unzip -q "${APK_PATH}" "lib/arm64-v8a/*" -d "${WORK_DIR}" 2>/dev/null || true

LIB_FILES=$(find "${WORK_DIR}" -type f || true)
if [[ -z "${LIB_FILES}" ]]; then
    echo "INFO: No native libraries bundled inside APK lib/arm64-v8a/ directory."
    exit 0
fi

# Build list of all available lib*.so names in arm64-v8a
AVAILABLE_LIBS=""
for f in ${LIB_FILES}; do
    bname=$(basename "${f}")
    if [[ ! "${bname}" =~ ^lib.*\.so$ ]]; then
        echo "FAIL: File '${bname}' does not start with 'lib' and end with '.so'!" >&2
        exit 1
    fi
    AVAILABLE_LIBS="${AVAILABLE_LIBS} ${bname}"
done

echo "Available lib*.so in APK: ${AVAILABLE_LIBS}"

SYSTEM_LIBS="libc.so libm.so libdl.so liblog.so libstdc++.so"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
GLIBC_MANIFEST_PATH="${WORK_DIR}/assets/glibc-farm-manifest.json"
unzip -q "${APK_PATH}" "assets/glibc-farm-manifest.json" -d "${WORK_DIR}" 2>/dev/null || true
if [[ ! -f "${GLIBC_MANIFEST_PATH}" ]]; then
    echo "FAIL: Missing assets/glibc-farm-manifest.json inside APK!" >&2
    exit 1
fi

if command -v readelf >/dev/null 2>&1; then
    echo "--- readelf -d checks for each .so ---"
    for f in ${LIB_FILES}; do
        bname=$(basename "${f}")
        echo ""
        echo "File: ${bname}"
        readelf -d "${f}" | grep -E 'NEEDED|SONAME|RPATH|RUNPATH' || true

        # Check DT_NEEDED
        NEEDED_LIBS=$(readelf -d "${f}" | grep 'NEEDED' | sed -n 's/.*\[\(.*\)\]/\1/p' || true)
        for needed in ${NEEDED_LIBS}; do
            # Check if needed is system lib, present in available libs, or mapped glibc runtime lib in glibc-farm-manifest.json
            is_valid=false
            if [[ "${bname}" == libg_*.so ]]; then
                mapped=$(python3 -c "import json,sys; m=json.load(open(sys.argv[1])); print(m.get(sys.argv[2],''))" "${GLIBC_MANIFEST_PATH}" "${needed}")
                if [[ -n "${mapped}" ]]; then
                    for av in ${AVAILABLE_LIBS}; do
                        if [[ "${mapped}" == "${av}" ]]; then
                            is_valid=true
                            break
                        fi
                    done
                fi
            else
                for sys in ${SYSTEM_LIBS}; do
                    if [[ "${needed}" == "${sys}" ]]; then
                        is_valid=true
                        break
                    fi
                done
                if [[ "${is_valid}" != "true" ]]; then
                    for av in ${AVAILABLE_LIBS}; do
                        if [[ "${needed}" == "${av}" ]]; then
                            is_valid=true
                            break
                        fi
                    done
                fi
            fi

            if [[ "${is_valid}" != "true" ]]; then
                echo "FAIL: ${bname} requires DT_NEEDED '${needed}', which is not present as a lib*.so in the package or a permitted system library!" >&2
                exit 1
            fi
        done
    done
fi

echo "--- Python ELF Bionic verification (16KB p_align, PT_INTERP, DT_NEEDED, com.termux) ---"
python3 "${SCRIPT_DIR}/patch-elf-bionic.py" --verify "${WORK_DIR}/lib/arm64-v8a" --strict-termux-strings

echo "--- Verifying repo shell scripts (bash -n) ---"
for sh_file in "${SCRIPT_DIR}"/*.sh; do
    [[ -f "${sh_file}" ]] || continue
    bash -n "${sh_file}"
done

echo "--- Verifying assets/tools/tools-support scripts & com.termux neutrality ---"
if unzip -Z1 "${APK_PATH}" | grep -E '^assets/tools/tools-support\.tar(\.gz)?$' >/dev/null; then
    unzip -q "${APK_PATH}" "assets/tools/*" -d "${WORK_DIR}"
    TOOLS_EXTRACT="${WORK_DIR}/tools_extract"
    mkdir -p "${TOOLS_EXTRACT}"
    if [[ -f "${WORK_DIR}/assets/tools/tools-support.tar.gz" ]]; then
        tar -xzf "${WORK_DIR}/assets/tools/tools-support.tar.gz" -C "${TOOLS_EXTRACT}"
    elif [[ -f "${WORK_DIR}/assets/tools/tools-support.tar" ]]; then
        tar -xf "${WORK_DIR}/assets/tools/tools-support.tar" -C "${TOOLS_EXTRACT}"
    else
        echo "FAIL: Missing assets/tools/tools-support archive inside APK!" >&2
        exit 1
    fi
    if grep -rn "com\.termux" "${TOOLS_EXTRACT}" >/dev/null 2>&1; then
        echo "FAIL: Found com.termux string inside assets/tools/tools-support!" >&2
        grep -rn "com\.termux" "${TOOLS_EXTRACT}" >&2 || true
        exit 1
    fi
    while IFS= read -r -d '' sf; do
        if [[ "${sf}" == *.sh || "${sf}" == *.seed ]] && [[ "${sf}" != *gitconfig.seed ]]; then
            bash -n "${sf}"
        elif head -n 1 "${sf}" 2>/dev/null | grep -qE '^#!/.*(sh|bash)\b'; then
            bash -n "${sf}"
        fi
    done < <(find "${TOOLS_EXTRACT}" -type f -print0)
    echo "PASS: tools-support scripts passed bash -n and zero com.termux check."
else
    echo "FAIL: Neither assets/tools/tools-support.tar.gz nor assets/tools/tools-support.tar found in APK!" >&2
    exit 1
fi

SDK_BUILD_TOOLS="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android/sdk}}/build-tools"

# 3. Check AndroidManifest.xml with aapt2
AAPT2_BIN=$(command -v aapt2 || find "${SDK_BUILD_TOOLS}" -name aapt2 -type f 2>/dev/null | sort -V | tail -n 1 || true)
if [[ -n "${AAPT2_BIN}" && -x "${AAPT2_BIN}" ]]; then
    echo "Checking AndroidManifest.xml with aapt2..."
    "${AAPT2_BIN}" dump xmltree "${APK_PATH}" --file AndroidManifest.xml >/dev/null
    echo "PASS: AndroidManifest.xml parsed cleanly by aapt2."
else
    echo "WARN: 'aapt2' not found, skipping manifest check."
fi

# 4. Check zipalign
ZIPALIGN_BIN=$(command -v zipalign || find "${SDK_BUILD_TOOLS}" -name zipalign -type f 2>/dev/null | sort -V | tail -n 1 || true)
if [[ -n "${ZIPALIGN_BIN}" && -x "${ZIPALIGN_BIN}" ]]; then
    echo "Checking 4-byte and page zipalign..."
    "${ZIPALIGN_BIN}" -c -p 4 "${APK_PATH}"
    echo "PASS: APK is 4-byte/page zipaligned."
else
    echo "WARN: 'zipalign' not found, skipping zipalign check."
fi

# 5. Check APK signature with apksigner
APKSIGNER_BIN=$(command -v apksigner || find "${SDK_BUILD_TOOLS}" -name apksigner -type f 2>/dev/null | sort -V | tail -n 1 || true)
if [[ -n "${APKSIGNER_BIN}" && -x "${APKSIGNER_BIN}" ]]; then
    echo "Checking APK signature with apksigner..."
    "${APKSIGNER_BIN}" verify --verbose --min-sdk-version 29 "${APK_PATH}"
    echo "PASS: APK signature verified."
else
    echo "WARN: 'apksigner' not found, skipping signature check."
fi

echo "=== All APK verifications PASSED ==="
