#!/usr/bin/env python3
"""
scripts/patch-elf-bionic.py
Pure-Python ELF64 (aarch64) patcher and verifier for Android Bionic jniLibs.

Provides a zero-dependency alternative to `patchelf` for environments without
`patchelf` or `readelf`:
  --patch <dir>   Rewrites Termux DT_NEEDED, DT_SONAME, DT_RPATH/DT_RUNPATH ($ORIGIN),
                  and PT_INTERP (/system/bin/linker64) in-place inside .dynstr.
  --verify <dir>  Verifies all *.so files in <dir> pass Android Bionic linking rules:
                  - Filename matches lib*.so
                  - PT_INTERP (if present) is /system/bin/linker64
                  - No DT_RPATH or DT_RUNPATH points to /data/data/com.termux
                  - Every DT_NEEDED is an Android system library or a staged lib*.so
                  - DT_SONAME (if present) matches the staged filename
"""

import argparse
import glob
import json
import os
import re
import struct
import sys

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
EM_AARCH64 = 183

PT_LOAD = 1
PT_DYNAMIC = 2
PT_INTERP = 3

DT_NULL = 0
DT_NEEDED = 1
DT_STRTAB = 5
DT_SYMTAB = 6
DT_STRSZ = 10
DT_SYMENT = 11
DT_SONAME = 14
DT_RPATH = 15
DT_RUNPATH = 29

SYSTEM_LIBS = {
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libstdc++.so",
}

NEEDED_REPLACEMENTS = {
    "libz.so.1": "libz1.so",
    "libsqlite3.so.0": "libsql3.so",
    "libsqlite3.so.3": "libsql3.so",
    "libsqlite3.so": "libsql3.so",
    "libcrypto.so.3": "libcrypto3.so",
    "libssl.so.3": "libssl3.so",
    "libicudata.so.79": "libicudata79.so",
    "libicui18n.so.79": "libicui18n79.so",
    "libicuuc.so.79": "libicuuc79.so",
    # Shared Bionic compatibility library
    "libandroid-support.so": "libandroid_support.so",
    # Tier 1: bash, busybox, core libs
    "libreadline.so.8": "libt_readline.so",
    "libiconv.so": "libt_icv.so",
    "libncursesw.so.6": "libt_ncurses.so",
    "libbusybox.so.1.38.0": "libt_bbcore.so",
    "libandroid-selinux.so": "libt_selinux.so",
    # Tier 2: git, curl, less, http libs
    "libcurl.so": "libt_cl.so",
    "libnghttp2.so": "libt_ngh2.so",
    "libnghttp3.so": "libt_ngh3.so",
    "libngtcp2.so": "libt_ngtp.so",
    "libngtcp2_crypto_ossl.so": "libt_ngtp_ossl.so",
    "libssh2.so": "libt_sh.so",
    "libexpat.so.1": "libt_expat.so",
    # Tier 3: openssh client + ldns + editline + krb5
    "libldns.so": "libt_ld.so",
    "libedit.so": "libt_ed.so",
    "libgssapi_krb5.so.2": "libt_gsskrb5.so",
    "libkrb5.so.3": "libt_krb5.so",
    "libk5crypto.so.3": "libt_k5cryp.so",
    "libcom_err.so.3": "libt_comerr.so",
    "libkrb5support.so.0": "libt_krb5sup.so",
    "libandroid-glob.so": "libt_glob.so",
    "libresolv_wrapper.so": "libt_reswrap.so",
    # Tier 4: Python 3.14 & dynload shared dependencies
    "libandroid-posix-semaphore.so": "libt_posix_sem.so",
    "libbz2.so.1.0": "libt_bz2.so",
    "liblzma.so.5": "libt_lzma.so",
    "libpanelw.so.6": "libt_panelw.so",
    "libzstd.so.1": "libt_zstd.so",
}

TERMUX_PREFIX_BYTES = b"/data/data/com.termux"
LEGACY_ENOTDIR_PREFIX_BYTES = b"/dev/null/tmx_disable"
NEUTRAL_PREFIX_BYTES = b"/system/etc/tmx_disab"
assert len(TERMUX_PREFIX_BYTES) == len(NEUTRAL_PREFIX_BYTES) == len(LEGACY_ENOTDIR_PREFIX_BYTES)

def load_glibc_farm_manifest() -> dict:
    repo_root = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
    manifest_path = os.path.join(repo_root, "app", "src", "main", "assets", "glibc-farm-manifest.json")
    if os.path.isfile(manifest_path):
        with open(manifest_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict) and data:
            return {str(k): str(v) for k, v in data.items()}
    return {
        "ld-linux-aarch64.so.1": "libg_ld.so",
        "libc.so.6": "libg_c.so",
        "libm.so.6": "libg_m.so",
        "libpthread.so.0": "libg_pthread.so",
        "libdl.so.2": "libg_dl.so",
        "librt.so.1": "libg_rt.so",
        "libresolv.so.2": "libg_resolv.so",
        "libutil.so.1": "libg_util.so",
        "libnss_files.so.2": "libg_nss_files.so",
        "libnss_dns.so.2": "libg_nss_dns.so",
    }


GLIBC_SONAME_TO_FILE = load_glibc_farm_manifest()
GLIBC_FILE_TO_SONAME = {v: k for k, v in GLIBC_SONAME_TO_FILE.items()}

ICU_SONAME_RE = re.compile(r"^(libicu(?:data|i18n|uc))\.so\.(\d+)$")


def map_needed_name(name: str) -> str:
    if name in NEEDED_REPLACEMENTS:
        return NEEDED_REPLACEMENTS[name]
    m = ICU_SONAME_RE.match(name)
    if m:
        return f"{m.group(1)}{m.group(2)}.so"
    return name


class Elf64Info:
    def __init__(self, path: str, data: bytearray):
        self.path = path
        self.data = data

        if len(data) < 64 or data[:4] != ELF_MAGIC:
            raise ValueError(f"{path}: Not an ELF file")
        if data[4] != ELFCLASS64 or data[5] != ELFDATA2LSB:
            raise ValueError(f"{path}: Expected ELF64 little-endian")

        e_machine = struct.unpack_from("<H", data, 18)[0]
        if e_machine != EM_AARCH64:
            raise ValueError(f"{path}: Expected EM_AARCH64 (183), got {e_machine}")

        self.e_phoff = struct.unpack_from("<Q", data, 32)[0]
        self.e_shoff = struct.unpack_from("<Q", data, 40)[0]
        self.e_phentsize = struct.unpack_from("<H", data, 54)[0]
        self.e_phnum = struct.unpack_from("<H", data, 56)[0]
        self.e_shentsize = struct.unpack_from("<H", data, 58)[0]
        self.e_shnum = struct.unpack_from("<H", data, 60)[0]
        self.e_shstrndx = struct.unpack_from("<H", data, 62)[0]

        self.pt_loads = []
        self.pt_load_aligns = []
        self.pt_dynamic = None
        self.pt_interp = None
        for i in range(self.e_phnum):
            off = self.e_phoff + i * self.e_phentsize
            p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
                "<IIQQQQQQ", data, off
            )
            if p_type == PT_LOAD:
                self.pt_loads.append((p_vaddr, p_filesz, p_offset))
                self.pt_load_aligns.append(p_align)
            elif p_type == PT_DYNAMIC:
                self.pt_dynamic = (p_offset, p_filesz)
            elif p_type == PT_INTERP:
                self.pt_interp = (p_offset, p_filesz)

        self.sections = {}
        if self.e_shoff and self.e_shnum and self.e_shstrndx < self.e_shnum:
            shstr_off, shstr_sz = struct.unpack_from(
                "<QQ", data, self.e_shoff + self.e_shstrndx * self.e_shentsize + 24
            )
            shstr = bytes(data[shstr_off : shstr_off + shstr_sz])
            for i in range(self.e_shnum):
                off = self.e_shoff + i * self.e_shentsize
                sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size, _, _, _, sh_entsize = struct.unpack_from(
                    "<IIQQQQIIQQ", data, off
                )
                end = shstr.find(b"\x00", sh_name)
                name = shstr[sh_name:end].decode("utf-8", "replace")
                self.sections[name] = (sh_type, sh_addr, sh_offset, sh_size, sh_entsize)

        self.dyn_off, self.dyn_size = self._find_dynamic()
        self.dyn_entries = []
        strtab_va = None
        strsz = 0
        symtab_va = None
        syment = 24
        if self.dyn_off is not None:
            for i in range(0, self.dyn_size, 16):
                tag, val = struct.unpack_from("<qQ", data, self.dyn_off + i)
                if tag == DT_NULL:
                    break
                self.dyn_entries.append((self.dyn_off + i, tag, val))
                if tag == DT_STRTAB:
                    strtab_va = val
                elif tag == DT_STRSZ:
                    strsz = val
                elif tag == DT_SYMTAB:
                    symtab_va = val
                elif tag == DT_SYMENT:
                    syment = val

        self.dynstr_off, self.dynstr_size = self._find_dynstr(strtab_va, strsz)
        self.sym_ranges = self._collect_protected_str_ranges(symtab_va, syment)

    def _vaddr_to_offset(self, vaddr: int):
        for va, fsz, off in self.pt_loads:
            if va <= vaddr < va + fsz:
                return off + (vaddr - va)
        return None

    def _find_dynamic(self):
        if ".dynamic" in self.sections:
            _, _, off, sz, _ = self.sections[".dynamic"]
            return off, sz
        if self.pt_dynamic:
            return self.pt_dynamic
        return None, 0

    def _find_dynstr(self, strtab_va, strsz):
        if ".dynstr" in self.sections:
            _, _, off, sz, _ = self.sections[".dynstr"]
            return off, sz
        if strtab_va is not None and strsz > 0:
            off = self._vaddr_to_offset(strtab_va)
            if off is not None:
                return off, strsz
        return None, 0

    def _collect_protected_str_ranges(self, symtab_va, syment):
        ranges = []
        if self.dynstr_off is None:
            return ranges
        dynstr = self.data[self.dynstr_off : self.dynstr_off + self.dynstr_size]

        # Protect .dynsym st_name entries
        if ".dynsym" in self.sections:
            _, _, sym_off, sym_sz, entsz = self.sections[".dynsym"]
            entsz = entsz or syment or 24
            for pos in range(sym_off, sym_off + sym_sz, entsz):
                st_name = struct.unpack_from("<I", self.data, pos)[0]
                if st_name < len(dynstr):
                    end = dynstr.find(b"\x00", st_name)
                    if end != -1:
                        ranges.append((st_name, end))

        # Protect .gnu.version_r vna_name version tags (e.g., OPENSSL_3.0.0)
        if ".gnu.version_r" in self.sections:
            _, _, vr_off, vr_sz, _ = self.sections[".gnu.version_r"]
            off = vr_off
            vr_end = vr_off + vr_sz
            while off < vr_end:
                _, vn_cnt, _, vn_aux, vn_next = struct.unpack_from("<HHIII", self.data, off)
                aoff = off + vn_aux
                for _ in range(vn_cnt):
                    _, _, _, vna_name, vna_next = struct.unpack_from("<IHHII", self.data, aoff)
                    if vna_name < len(dynstr):
                        end = dynstr.find(b"\x00", vna_name)
                        if end != -1:
                            ranges.append((vna_name, end))
                    if vna_next == 0:
                        break
                    aoff += vna_next
                if vn_next == 0:
                    break
                off += vn_next

        # Protect .gnu.version_d non-base vda_name version tags (e.g., ZLIB_1.2.0)
        if ".gnu.version_d" in self.sections:
            _, _, vd_off, vd_sz, _ = self.sections[".gnu.version_d"]
            off = vd_off
            vd_end = vd_off + vd_sz
            while off < vd_end:
                _, vd_flags, _, vd_cnt, _, vd_aux, vd_next = struct.unpack_from("<HHHHIII", self.data, off)
                if (vd_flags & 1) == 0:  # not VER_FLG_BASE
                    aoff = off + vd_aux
                    for _ in range(vd_cnt):
                        vda_name, vda_next = struct.unpack_from("<II", self.data, aoff)
                        if vda_name < len(dynstr):
                            end = dynstr.find(b"\x00", vda_name)
                            if end != -1:
                                ranges.append((vda_name, end))
                        if vda_next == 0:
                            break
                        aoff += vda_next
                if vd_next == 0:
                    break
                off += vd_next

        return ranges

    def get_interp(self):
        if not self.pt_interp:
            return None
        off, sz = self.pt_interp
        raw = bytes(self.data[off : off + sz])
        return raw.split(b"\x00", 1)[0].decode("utf-8", "replace")

    def read_dynstr(self, str_idx: int) -> str:
        if self.dynstr_off is None or str_idx >= self.dynstr_size:
            return ""
        start = self.dynstr_off + str_idx
        end = self.data.find(b"\x00", start, self.dynstr_off + self.dynstr_size)
        if end == -1:
            end = self.dynstr_off + self.dynstr_size
        return bytes(self.data[start:end]).decode("utf-8", "replace")

    def replace_dynstr_inplace(self, str_idx: int, new_value: str) -> bool:
        if self.dynstr_off is None or str_idx >= self.dynstr_size:
            raise RuntimeError(f"{self.path}: .dynstr missing or invalid offset {str_idx}")
        start = self.dynstr_off + str_idx
        end = self.data.find(b"\x00", start, self.dynstr_off + self.dynstr_size)
        if end == -1:
            raise RuntimeError(f"{self.path}: Unterminated string in .dynstr at {str_idx}")

        old_len = end - start
        old_bytes = bytes(self.data[start:end])
        new_bytes = new_value.encode("utf-8")

        if old_bytes == new_bytes:
            return False

        if len(new_bytes) > old_len:
            raise RuntimeError(
                f"{self.path}: Cannot replace '{old_bytes.decode('utf-8', 'replace')}' ({old_len}B) "
                f"with '{new_value}' ({len(new_bytes)}B) in-place; install patchelf or use a shorter SONAME."
            )

        str_end_idx = str_idx + old_len
        for ps, pe in self.sym_ranges:
            if not (str_end_idx < ps or str_idx > pe):
                raise RuntimeError(
                    f"{self.path}: .dynstr slice [{str_idx}, {str_end_idx}] overlaps protected symbol range [{ps}, {pe}]"
                )

        # Write new string followed by null-padding over the old slot
        padded = new_bytes + b"\x00" * (old_len - len(new_bytes))
        self.data[start:end] = padded
        return True


def neutralize_termux_strings_in_elf(elf: Elf64Info) -> bool:
    """
    Neutralize hardcoded /data/data/com.termux paths inside .rodata / .data sections
    (keeping exact byte lengths and preserving functional Android fallbacks where needed).
    Never touches .text code sections or V8 snapshots inside libnode.so.
    """
    if os.path.basename(elf.path) == "libnode.so":
        return False

    changed = False
    target_sections = [
        sec for name, sec in elf.sections.items()
        if name.startswith(".rodata") or name.startswith(".debug_") or name in (".data", ".data.rel.ro", ".interp")
    ]
    # Fallback when section headers are stripped: still never touch .text; only patch if sections exist
    for _, _, sec_off, sec_sz, _ in target_sections:
        if sec_sz <= 0 or sec_off + sec_sz > len(elf.data):
            continue
        sec_end = sec_off + sec_sz

        # 1) Allow scp/sftp to locate ssh via $PATH by replacing _PATH_SSH_PROGRAM with "ssh"
        old_ssh = b"/data/data/com.termux/files/usr/bin/ssh\x00"
        new_ssh = b"ssh" + b"\x00" * (len(old_ssh) - 3)
        pos = sec_off
        while True:
            idx = elf.data.find(old_ssh, pos, sec_end)
            if idx == -1:
                break
            elf.data[idx : idx + len(old_ssh)] = new_ssh
            changed = True
            pos = idx + len(old_ssh)

        # 2) Redirect compiled-in _PATH_BSHELL (Bionic & glibc) -> /system/bin/sh
        for old_sh in (b"/data/data/com.termux/files/usr/bin/sh\x00", b"/data/data/com.termux/files/usr/glibc/bin/sh\x00"):
            new_sh = b"/system/bin/sh" + b"\x00" * (len(old_sh) - 14)
            pos = sec_off
            while True:
                idx = elf.data.find(old_sh, pos, sec_end)
                if idx == -1:
                    break
                elf.data[idx : idx + len(old_sh)] = new_sh
                changed = True
                pos = idx + len(old_sh)

        # 2b) Redirect glibc etc/hosts to Android /system/etc/hosts
        old_hosts = b"/data/data/com.termux/files/usr/glibc/etc/hosts\x00"
        new_hosts = b"/system/etc/hosts" + b"\x00" * (len(old_hosts) - 16)
        pos = sec_off
        while True:
            idx = elf.data.find(old_hosts, pos, sec_end)
            if idx == -1:
                break
            elf.data[idx : idx + len(old_hosts)] = new_hosts
            changed = True
            pos = idx + len(old_hosts)

        # 3) Neutralize all remaining /data/data/com.termux (and legacy /dev/null/tmx_disable) substrings in place
        for bad_prefix in (TERMUX_PREFIX_BYTES, LEGACY_ENOTDIR_PREFIX_BYTES):
            pos = sec_off
            while True:
                idx = elf.data.find(bad_prefix, pos, sec_end)
                if idx == -1:
                    break
                elf.data[idx : idx + len(bad_prefix)] = NEUTRAL_PREFIX_BYTES
                changed = True
                pos = idx + len(bad_prefix)

    return changed


GLIBC_ETC_FILES = (
    "resolv.conf",
    "nsswitch.conf",
    "host.conf",
    "gai.conf",
    "hosts",
    "services",
    "protocols",
    "networks",
)

GLIBC_RUNTIME_ETC_PREFIX = b"/data/data/com.example.vscodium/files/e/"


def patch_glibc_config_paths_in_elf(elf: Elf64Info) -> bool:
    """
    Patch glibc resolver/NSS/shell paths in .rodata / .data of libg_c.so and libg_resolv.so
    without touching DT_SONAME, DT_NEEDED, or .dynstr.
    """
    changed = False
    target_sections = [
        sec for name, sec in elf.sections.items()
        if name.startswith(".rodata") or name in (".data", ".data.rel.ro")
    ]
    replacements = []
    for cfg in GLIBC_ETC_FILES:
        old_b = b"/data/data/com.termux/files/usr/glibc/etc/" + cfg.encode("ascii") + b"\x00"
        new_base = GLIBC_RUNTIME_ETC_PREFIX + cfg.encode("ascii") + b"\x00"
        if len(new_base) > len(old_b):
            raise RuntimeError(f"Glibc replacement path too long for {cfg}: {len(new_base)} > {len(old_b)}")
        replacements.append((old_b, new_base + b"\x00" * (len(old_b) - len(new_base))))

    old_sh = b"/data/data/com.termux/files/usr/glibc/bin/sh\x00"
    new_sh = b"/system/bin/sh\x00" + b"\x00" * (len(old_sh) - 15)
    replacements.append((old_sh, new_sh))

    for _, _, sec_off, sec_sz, _ in target_sections:
        if sec_sz <= 0 or sec_off + sec_sz > len(elf.data):
            continue
        sec_end = sec_off + sec_sz
        for old_b, new_b in replacements:
            pos = sec_off
            while True:
                idx = elf.data.find(old_b, pos, sec_end)
                if idx == -1:
                    break
                elf.data[idx : idx + len(old_b)] = new_b
                changed = True
                pos = idx + len(old_b)
    return changed


def patch_directory(target_dir: str, neutralize_termux: bool = False) -> int:
    so_files = sorted(glob.glob(os.path.join(target_dir, "*.so")))
    if not so_files:
        print(f"ERROR: No .so files found in {target_dir}", file=sys.stderr)
        return 1

    patched_count = 0
    for path in so_files:
        fname = os.path.basename(path)
        # Never modify libpty.so
        if fname == "libpty.so":
            continue
        if fname.startswith("libg_"):
            if fname in ("libg_c.so", "libg_resolv.so"):
                with open(path, "rb") as f:
                    raw = bytearray(f.read())
                elf = Elf64Info(path, raw)
                if patch_glibc_config_paths_in_elf(elf):
                    tmp_path = f"{path}.patchtmp"
                    with open(tmp_path, "wb") as out:
                        out.write(elf.data)
                    os.chmod(tmp_path, 0o755)
                    os.replace(tmp_path, path)
                    patched_count += 1
                    print(f"  Patched glibc runtime config paths: {fname}")
            continue

        with open(path, "rb") as f:
            raw = bytearray(f.read())

        elf = Elf64Info(path, raw)
        changed = False

        # Verify 16KB (0x4000) page alignment on PT_LOAD segments
        for pa in elf.pt_load_aligns:
            if pa < 0x4000:
                raise RuntimeError(f"{path}: PT_LOAD alignment {hex(pa)} is < 0x4000")

        # Ensure PT_INTERP (if present on Bionic executables) is /system/bin/linker64
        interp = elf.get_interp()
        if interp is not None and interp != "/system/bin/linker64":
            p_off, p_sz = elf.pt_interp
            target_interp = b"/system/bin/linker64\x00"
            if len(target_interp) > p_sz:
                raise RuntimeError(f"{path}: PT_INTERP too small ({p_sz}B) for /system/bin/linker64")
            elf.data[p_off : p_off + p_sz] = target_interp + b"\x00" * (p_sz - len(target_interp))
            changed = True

        for _, tag, val in elf.dyn_entries:
            if tag == DT_NEEDED:
                old_name = elf.read_dynstr(val)
                new_name = map_needed_name(old_name)
                if new_name != old_name:
                    if elf.replace_dynstr_inplace(val, new_name):
                        changed = True
            elif tag == DT_SONAME:
                old_soname = elf.read_dynstr(val)
                if old_soname != fname:
                    if elf.replace_dynstr_inplace(val, fname):
                        changed = True
            elif tag in (DT_RPATH, DT_RUNPATH):
                old_rpath = elf.read_dynstr(val)
                if old_rpath != "$ORIGIN":
                    if elf.replace_dynstr_inplace(val, "$ORIGIN"):
                        changed = True

        if neutralize_termux and neutralize_termux_strings_in_elf(elf):
            changed = True

        if changed:
            tmp_path = f"{path}.patchtmp"
            with open(tmp_path, "wb") as out:
                out.write(elf.data)
            os.chmod(tmp_path, 0o755)
            os.replace(tmp_path, path)
            patched_count += 1
            print(f"  Patched ELF: {fname}")

    print(f"ELF patching complete ({patched_count} file(s) updated).")
    return 0


def verify_directory(target_dir: str, strict_termux_rodata: bool = False) -> int:
    so_files = sorted(glob.glob(os.path.join(target_dir, "*")))
    so_files = [p for p in so_files if os.path.isfile(p)]
    if not so_files:
        print(f"INFO: No native libraries found in {target_dir}")
        return 0

    available = set()
    for path in so_files:
        bname = os.path.basename(path)
        if not (bname.startswith("lib") and bname.endswith(".so")):
            print(f"FAIL: '{bname}' does not match lib*.so", file=sys.stderr)
            return 1
        available.add(bname)

    errors = []
    for path in so_files:
        bname = os.path.basename(path)
        with open(path, "rb") as f:
            raw = bytearray(f.read())
        elf = Elf64Info(path, raw)

        for pa in elf.pt_load_aligns:
            if pa < 0x4000:
                errors.append(f"{bname}: PT_LOAD alignment {hex(pa)} < 0x4000 (16KB page requirement)")

        is_glibc = bname.startswith("libg_")
        interp = elf.get_interp()
        if not is_glibc:
            if interp is not None and interp != "/system/bin/linker64":
                errors.append(f"{bname}: unexpected PT_INTERP '{interp}' (expected /system/bin/linker64)")

        needed_list = []
        soname = None
        rpath = None
        runpath = None
        for _, tag, val in elf.dyn_entries:
            if tag == DT_NEEDED:
                needed_list.append(elf.read_dynstr(val))
            elif tag == DT_SONAME:
                soname = elf.read_dynstr(val)
            elif tag == DT_RPATH:
                rpath = elf.read_dynstr(val)
            elif tag == DT_RUNPATH:
                runpath = elf.read_dynstr(val)

        if is_glibc:
            expected_soname = GLIBC_FILE_TO_SONAME.get(bname)
            if not expected_soname:
                errors.append(f"{bname}: unmapped glibc library (missing from glibc-farm-manifest.json)")
            elif soname is None:
                errors.append(f"{bname}: missing required glibc DT_SONAME (expected '{expected_soname}')")
            elif soname != expected_soname:
                errors.append(f"{bname}: glibc DT_SONAME '{soname}' does not match expected '{expected_soname}'")
            for rp_label, rp_val in (("DT_RPATH", rpath), ("DT_RUNPATH", runpath)):
                if rp_val is not None and "termux" in rp_val:
                    errors.append(f"{bname}: glibc {rp_label} '{rp_val}' references termux")
            for needed in needed_list:
                if "termux" in needed:
                    errors.append(f"{bname}: DT_NEEDED '{needed}' references termux")
                mapped_so = GLIBC_SONAME_TO_FILE.get(needed)
                if not mapped_so or mapped_so not in available:
                    errors.append(
                        f"{bname}: unresolved glibc DT_NEEDED '{needed}' (expected mapped lib in {sorted(available)})"
                    )
        else:
            if soname is not None and soname != bname:
                errors.append(f"{bname}: DT_SONAME '{soname}' does not match filename '{bname}'")

            for rp_label, rp_val in (("DT_RPATH", rpath), ("DT_RUNPATH", runpath)):
                if rp_val is not None and ("termux" in rp_val or rp_val != "$ORIGIN"):
                    errors.append(f"{bname}: {rp_label} '{rp_val}' should be '$ORIGIN'")

            for needed in needed_list:
                if "termux" in needed:
                    errors.append(f"{bname}: DT_NEEDED '{needed}' references termux")
                if needed not in SYSTEM_LIBS and needed not in available:
                    errors.append(
                        f"{bname}: unresolved DT_NEEDED '{needed}' (missing from system libs and {sorted(available)})"
                    )

        if bname != "libnode.so" and LEGACY_ENOTDIR_PREFIX_BYTES in raw:
            errors.append(
                f"{bname}: contains legacy {LEGACY_ENOTDIR_PREFIX_BYTES.decode()} string (causes ENOTDIR in OpenSSL/libc)"
            )

        # Termux glibc libraries (libg_*) preserve Termux SONAME/RUNPATH and ld.so search paths,
        # except libg_c.so and libg_resolv.so whose resolver/NSS/hosts/shell config paths MUST be patched to app filesDir/e/.
        if strict_termux_rodata and bname in ("libg_c.so", "libg_resolv.so"):
            for req_cfg in ("resolv.conf", "nsswitch.conf", "host.conf", "gai.conf", "hosts"):
                stale = b"/data/data/com.termux/files/usr/glibc/etc/" + req_cfg.encode("ascii") + b"\x00"
                if stale in raw:
                    errors.append(f"{bname}: contains unpatched glibc {req_cfg} Termux path")
            stale_sh = b"/data/data/com.termux/files/usr/glibc/bin/sh\x00"
            if stale_sh in raw:
                errors.append(f"{bname}: contains unpatched glibc /bin/sh Termux path")
            if bname == "libg_c.so" and (GLIBC_RUNTIME_ETC_PREFIX + b"resolv.conf\x00") not in raw:
                errors.append(f"{bname}: missing patched runtime resolv.conf path")

        if strict_termux_rodata and bname != "libnode.so" and not is_glibc:
            if TERMUX_PREFIX_BYTES in raw:
                errors.append(f"{bname}: contains unneutralized {TERMUX_PREFIX_BYTES.decode()} string")

    if any(b.startswith("libg_") for b in available):
        missing_farm = sorted(set(GLIBC_SONAME_TO_FILE.values()) - available)
        if missing_farm:
            errors.append(f"Incomplete glibc farm mapping: missing {missing_farm} from {target_dir}")

    if errors:
        for e in errors:
            print(f"FAIL: {e}", file=sys.stderr)
        return 1

    print(f"ELF verification PASSED for {len(so_files)} library/libraries in {target_dir}.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Patch and verify Android Bionic ELF64 binaries.")
    parser.add_argument("--patch", metavar="DIR", help="Patch DT_NEEDED/SONAME/RUNPATH in DIR")
    parser.add_argument("--neutralize-termux", action="store_true", help="Neutralize /data/data/com.termux in .rodata/.data during --patch")
    parser.add_argument("--verify", metavar="DIR", help="Verify ELF linking and alignment constraints in DIR")
    parser.add_argument("--strict-termux-strings", action="store_true", help="Fail if any non-V8 binary still contains /data/data/com.termux")
    args = parser.parse_args()

    if not args.patch and not args.verify:
        parser.error("Specify --patch DIR and/or --verify DIR")

    if args.patch:
        rc = patch_directory(args.patch, neutralize_termux=args.neutralize_termux)
        if rc != 0:
            return rc

    if args.verify:
        rc = verify_directory(args.verify, strict_termux_rodata=args.strict_termux_strings)
        if rc != 0:
            return rc

    return 0


if __name__ == "__main__":
    sys.exit(main())
