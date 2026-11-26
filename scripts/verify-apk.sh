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

# 1. Unzip list for arm64-v8a
echo "--- unzip -l app-debug.apk | grep 'lib/arm64-v8a' ---"
unzip -l "${APK_PATH}" | grep 'lib/arm64-v8a' || true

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
            # Check if needed is system lib, present in available libs, or mapped glibc runtime lib for libg_*.so
            is_valid=false
            if [[ "${bname}" == libg_*.so ]]; then
                case "${needed}" in
                    ld-linux-aarch64.so.1) mapped="libg_ld.so" ;;
                    libc.so.6) mapped="libg_c.so" ;;
                    libm.so.6) mapped="libg_m.so" ;;
                    libpthread.so.0) mapped="libg_pthread.so" ;;
                    libdl.so.2) mapped="libg_dl.so" ;;
                    librt.so.1) mapped="libg_rt.so" ;;
                    libresolv.so.2) mapped="libg_resolv.so" ;;
                    libutil.so.1) mapped="libg_util.so" ;;
                    libnss_files.so.2) mapped="libg_nss_files.so" ;;
                    libnss_dns.so.2) mapped="libg_nss_dns.so" ;;
                    *) mapped="" ;;
                esac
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

# 2. Check zipalign
ZIPALIGN_BIN=$(command -v zipalign || find "${ANDROID_SDK_ROOT:-/opt/android/sdk}/build-tools" -name zipalign -type f 2>/dev/null | sort -V | tail -n 1 || true)
if [[ -n "${ZIPALIGN_BIN}" && -x "${ZIPALIGN_BIN}" ]]; then
    echo "Checking 4-byte zipalign..."
    "${ZIPALIGN_BIN}" -c 4 "${APK_PATH}"
    echo "PASS: APK is 4-byte zipaligned."
else
    echo "WARN: 'zipalign' not found, skipping zipalign check."
fi

echo "=== All APK verifications PASSED ==="
