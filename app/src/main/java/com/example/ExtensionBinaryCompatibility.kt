package com.example

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Central native-binary inspector and per-extension compatibility cache.
 *
 * Scans executable and native files inside an extension folder (ignoring platform labels
 * as sole truth) to classify ELF architecture, OS/ABI, dynamic loader (`PT_INTERP`),
 * glibc symbol version requirements (`.gnu.version_r`), Windows PE, Mach-O, and shebang scripts.
 */
object ExtensionBinaryCompatibility {
    private const val TAG = "ExtBinaryCompat"
    private const val CACHE_FILE_NAME = ".vscodium-compat-cache.json"
    private const val CACHE_SCHEMA_VERSION = 1

    /** Version of glibc bundled in `app/src/main/jniLibs/arm64-v8a/libg_c.so` (`tools-manifest.lock`). */
    const val BUNDLED_GLIBC_VERSION = "2.44"
    const val SUPPORTED_SUMMARY =
        "arm64 (aarch64) glibc (<= $BUNDLED_GLIBC_VERSION), Android Bionic (/system/bin/linker64), static PIE ELF, or shebang scripts"

    enum class BinaryKind {
        ELF_EXECUTABLE,
        ELF_SHARED_OR_NODE,
        WINDOWS_PE,
        MACHO,
        SHEBANG_SCRIPT
    }

    enum class LibcType(val label: String) {
        GLIBC("glibc"),
        MUSL("musl"),
        BIONIC("bionic"),
        STATIC_PIE("static-pie"),
        STATIC_EXEC("static-exec"),
        NONE("none"),
        UNKNOWN("unknown")
    }

    enum class CompatibilityStatus {
        SUPPORTED_BIONIC,
        SUPPORTED_GLIBC,
        SUPPORTED_STATIC_PIE,
        SUPPORTED_SCRIPT,
        UNSUPPORTED
    }

    data class BinaryInspection(
        val relativePath: String,
        val kind: BinaryKind,
        val status: CompatibilityStatus,
        val arch: String,
        val osFormat: String,
        val libc: LibcType,
        val interp: String? = null,
        val requiredGlibcVersion: String? = null,
        val reason: String? = null
    ) {
        val isSupported: Boolean get() = status != CompatibilityStatus.UNSUPPORTED

        fun toJson(): JSONObject = JSONObject().apply {
            put("relativePath", relativePath)
            put("kind", kind.name)
            put("status", status.name)
            put("arch", arch)
            put("osFormat", osFormat)
            put("libc", libc.name)
            if (!interp.isNullOrBlank()) put("interp", interp)
            if (!requiredGlibcVersion.isNullOrBlank()) put("requiredGlibcVersion", requiredGlibcVersion)
            if (!reason.isNullOrBlank()) put("reason", reason)
        }

        companion object {
            fun fromJson(obj: JSONObject?): BinaryInspection? {
                if (obj == null) return null
                val rel = obj.optString("relativePath", "").trim()
                if (rel.isEmpty()) return null
                val kind = runCatching { BinaryKind.valueOf(obj.optString("kind")) }.getOrNull() ?: return null
                val status = runCatching { CompatibilityStatus.valueOf(obj.optString("status")) }.getOrNull() ?: return null
                val libc = runCatching { LibcType.valueOf(obj.optString("libc")) }.getOrNull() ?: LibcType.UNKNOWN
                return BinaryInspection(
                    relativePath = rel,
                    kind = kind,
                    status = status,
                    arch = obj.optString("arch", "unknown"),
                    osFormat = obj.optString("osFormat", "unknown"),
                    libc = libc,
                    interp = obj.optString("interp", "").takeIf { it.isNotBlank() },
                    requiredGlibcVersion = obj.optString("requiredGlibcVersion", "").takeIf { it.isNotBlank() },
                    reason = obj.optString("reason", "").takeIf { it.isNotBlank() }
                )
            }
        }
    }

    data class ExtensionCompatibilityReport(
        val extensionId: String,
        val version: String,
        val recordedTargetPlatform: String? = null,
        val binaries: List<BinaryInspection> = emptyList(),
        val scannedAtMs: Long = 0L
    ) {
        val unsupportedBinaries: List<BinaryInspection>
            get() = binaries.filter { !it.isSupported }

        val hasUnsupportedNativeBinary: Boolean
            get() = unsupportedBinaries.isNotEmpty()

        val hasSupportedGlibcBinary: Boolean
            get() = binaries.any { it.status == CompatibilityStatus.SUPPORTED_GLIBC }

        val primaryIssue: BinaryInspection?
            get() = unsupportedBinaries.firstOrNull()

        val isCompatible: Boolean
            get() = !hasUnsupportedNativeBinary && !OpenVsxClient.isUnsupportedTargetPlatform(recordedTargetPlatform)

        fun buildHeadlineSummary(): String? {
            val issue = primaryIssue
            if (issue != null) {
                return "${issue.relativePath}: ${issue.reason ?: "native binary not supported"}"
            }
            val tp = recordedTargetPlatform
            if (OpenVsxClient.isUnsupportedTargetPlatform(tp)) {
                return "Installed build targets $tp, which is not compatible with Android arm64."
            }
            return null
        }

        fun toJson(packageJsonMtime: Long, folderMtime: Long): JSONObject = JSONObject().apply {
            put("schemaVersion", CACHE_SCHEMA_VERSION)
            put("extensionId", extensionId)
            put("version", version)
            if (!recordedTargetPlatform.isNullOrBlank()) {
                put("recordedTargetPlatform", recordedTargetPlatform)
            }
            put("packageJsonMtime", packageJsonMtime)
            put("folderMtime", folderMtime)
            put("scannedAtMs", scannedAtMs)
            put("binaries", JSONArray().apply {
                for (b in binaries) put(b.toJson())
            })
        }

        companion object {
            fun fromCacheJson(
                obj: JSONObject?,
                expectedVersion: String,
                expectedTargetPlatform: String?,
                expectedPkgMtime: Long,
                expectedFolderMtime: Long
            ): ExtensionCompatibilityReport? {
                if (obj == null) return null
                if (obj.optInt("schemaVersion", -1) != CACHE_SCHEMA_VERSION) return null
                if (obj.optString("version", "") != expectedVersion) return null
                val cachedTp = OpenVsxClient.normalizeTargetPlatform(obj.optString("recordedTargetPlatform", ""))
                if (cachedTp != OpenVsxClient.normalizeTargetPlatform(expectedTargetPlatform)) return null
                if (obj.optLong("packageJsonMtime", -1L) != expectedPkgMtime) return null
                if (obj.optLong("folderMtime", -1L) != expectedFolderMtime) return null
                val arr = obj.optJSONArray("binaries") ?: return null
                val list = mutableListOf<BinaryInspection>()
                for (i in 0 until arr.length()) {
                    BinaryInspection.fromJson(arr.optJSONObject(i))?.let { list.add(it) }
                }
                return ExtensionCompatibilityReport(
                    extensionId = obj.optString("extensionId", ""),
                    version = expectedVersion,
                    recordedTargetPlatform = expectedTargetPlatform,
                    binaries = list,
                    scannedAtMs = obj.optLong("scannedAtMs", 0L)
                )
            }
        }
    }

    private val SKIP_TEXT_OR_ASSET_EXTENSIONS = setOf(
        "js", "mjs", "cjs", "ts", "tsx", "jsx", "json", "map", "md", "markdown",
        "txt", "css", "scss", "less", "html", "htm", "svg", "png", "jpg", "jpeg",
        "webp", "gif", "ico", "woff", "woff2", "ttf", "otf", "eot", "lock",
        "yaml", "yml", "xml", "toml", "ini", "cfg", "conf", "dts", "vsixmanifest"
    )

    private val EXECUTABLE_HINT_DIR_NAMES = setOf(
        "bin", ".bin", "prebuilds", "native", "dist", "out", "build", "scripts", "server", "cli", "resources"
    )

    private val NATIVE_FILE_EXTENSIONS = setOf("node", "so", "exe", "dll", "dylib", "bin")

    /**
     * Scans an installed extension folder for binaries using [CACHE_FILE_NAME] when fresh.
     */
    @JvmOverloads
    fun scanExtensionDirectory(
        extensionDir: File,
        extensionId: String,
        version: String,
        recordedTargetPlatform: String? = null,
        bundledGlibcVersion: String = BUNDLED_GLIBC_VERSION,
        bypassCache: Boolean = false
    ): ExtensionCompatibilityReport {
        val normalizedTp = OpenVsxClient.normalizeTargetPlatform(recordedTargetPlatform)
        val pkgFile = File(extensionDir, "package.json")
        val pkgMtime = if (pkgFile.exists()) pkgFile.lastModified() else 0L
        val folderMtime = extensionDir.lastModified()
        val cacheFile = File(extensionDir, CACHE_FILE_NAME)

        if (!bypassCache && cacheFile.exists() && cacheFile.isFile) {
            try {
                val cachedObj = JSONObject(cacheFile.readText(Charsets.UTF_8))
                val cachedReport = ExtensionCompatibilityReport.fromCacheJson(
                    obj = cachedObj,
                    expectedVersion = version,
                    expectedTargetPlatform = normalizedTp,
                    expectedPkgMtime = pkgMtime,
                    expectedFolderMtime = folderMtime
                )
                if (cachedReport != null) {
                    return cachedReport
                }
            } catch (_: Exception) {}
        }

        val declaredBins = extractPackageBinPaths(pkgFile, extensionDir)
        val canonicalRoot = runCatching { extensionDir.canonicalFile }.getOrElse { extensionDir }
        val rootPrefix = canonicalRoot.path.let { if (it.endsWith(File.separator)) it else it + File.separator }

        val inspections = mutableListOf<BinaryInspection>()
        val stack = ArrayDeque<Pair<File, Boolean>>()
        stack.addLast(canonicalRoot to false)

        while (stack.isNotEmpty()) {
            val (dir, inExecHintDir) = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                try {
                    if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                    if (child.isDirectory) {
                        val nameLower = child.name.lowercase()
                        if (nameLower == ".git") continue
                        val nextHint = inExecHintDir || nameLower in EXECUTABLE_HINT_DIR_NAMES
                        stack.addLast(child to nextHint)
                    } else if (child.isFile) {
                        if (child.name == CACHE_FILE_NAME) continue
                        val canonicalFile = child.canonicalFile
                        val relPath = if (canonicalFile.path.startsWith(rootPrefix)) {
                            canonicalFile.path.removePrefix(rootPrefix).replace('\\', '/')
                        } else {
                            child.name
                        }
                        if (!shouldInspectCandidateFile(child, relPath, inExecHintDir, declaredBins)) {
                            continue
                        }
                        inspectBinaryFile(
                            file = child,
                            relativePath = relPath,
                            bundledGlibcVersion = bundledGlibcVersion
                        )?.let { inspections.add(it) }
                    }
                } catch (_: Exception) {}
            }
        }

        val sorted = inspections.sortedWith(
            compareBy<BinaryInspection> { it.isSupported }.thenBy { it.relativePath }
        )
        val report = ExtensionCompatibilityReport(
            extensionId = extensionId,
            version = version,
            recordedTargetPlatform = normalizedTp,
            binaries = sorted,
            scannedAtMs = System.currentTimeMillis()
        )
        try {
            cacheFile.writeText(report.toJson(pkgMtime, folderMtime).toString(), Charsets.UTF_8)
            val postWriteFolderMtime = extensionDir.lastModified()
            if (postWriteFolderMtime != folderMtime) {
                cacheFile.writeText(report.toJson(pkgMtime, postWriteFolderMtime).toString(), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Unable to write compat cache for ${extensionDir.name}: ${e.message}")
        }
        return report
    }

    private fun extractPackageBinPaths(pkgFile: File, extensionDir: File): Set<String> {
        if (!pkgFile.exists() || !pkgFile.isFile) return emptySet()
        return try {
            val obj = JSONObject(pkgFile.readText(Charsets.UTF_8))
            val out = mutableSetOf<String>()
            when (val rawBin = obj.opt("bin")) {
                is String -> normalizeRelativeBin(rawBin)?.let { out.add(it) }
                is JSONObject -> {
                    val keys = rawBin.keys()
                    while (keys.hasNext()) {
                        normalizeRelativeBin(rawBin.optString(keys.next(), ""))?.let { out.add(it) }
                    }
                }
            }
            // Also check main if extension ships native entrypoint
            normalizeRelativeBin(obj.optString("main", ""))?.let {
                if (it.endsWith(".node") || !it.endsWith(".js")) out.add(it)
            }
            out
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun normalizeRelativeBin(raw: String): String? {
        val cleaned = raw.trim().replace('\\', '/').removePrefix("./").trimStart('/')
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun shouldInspectCandidateFile(
        file: File,
        relPath: String,
        inExecHintDir: Boolean,
        declaredBins: Set<String>
    ): Boolean {
        if (file.length() < 4L) return false
        val relNorm = relPath.removePrefix("./")
        if (relNorm in declaredBins) return true
        val name = file.name
        val dotIdx = name.lastIndexOf('.')
        val ext = if (dotIdx >= 0 && dotIdx < name.length - 1) name.substring(dotIdx + 1).lowercase() else ""
        if (ext in NATIVE_FILE_EXTENSIONS || name.contains(".so.")) return true
        if (ext in SKIP_TEXT_OR_ASSET_EXTENSIONS) {
            // Only inspect skipped asset extensions if explicitly marked executable or in package.json bin
            return file.canExecute() && inExecHintDir
        }
        return inExecHintDir || ext.isEmpty() || file.canExecute()
    }

    /**
     * Inspects a single file's magic header, ELF program/section headers, and GLIBC version symbols.
     */
    @JvmOverloads
    fun inspectBinaryFile(
        file: File,
        relativePath: String = file.name,
        bundledGlibcVersion: String = BUNDLED_GLIBC_VERSION
    ): BinaryInspection? {
        if (!file.exists() || !file.isFile) return null
        val fileLength = file.length()
        if (fileLength < 4L) return null

        return try {
            RandomAccessFile(file, "r").use { raf ->
                val headLen = minOf(512L, fileLength).toInt()
                val head = ByteArray(headLen)
                raf.readFully(head)

                // 1. Shebang script (#!)
                if (headLen >= 2 && head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte()) {
                    val firstLine = head.toString(Charsets.UTF_8).lineSequence().firstOrNull().orEmpty().trim()
                    return BinaryInspection(
                        relativePath = relativePath,
                        kind = BinaryKind.SHEBANG_SCRIPT,
                        status = CompatibilityStatus.SUPPORTED_SCRIPT,
                        arch = "script",
                        osFormat = "POSIX",
                        libc = LibcType.NONE,
                        interp = firstLine.removePrefix("#!").trim().takeIf { it.isNotEmpty() },
                        reason = null
                    )
                }

                // 2. Windows PE (MZ)
                if (headLen >= 2 && head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte()) {
                    val peArch = detectPeArchitecture(raf, head, fileLength)
                    return BinaryInspection(
                        relativePath = relativePath,
                        kind = BinaryKind.WINDOWS_PE,
                        status = CompatibilityStatus.UNSUPPORTED,
                        arch = peArch,
                        osFormat = "Windows PE",
                        libc = LibcType.NONE,
                        reason = "Wrong OS: Windows PE ($peArch) cannot execute on Android arm64."
                    )
                }

                // 3. macOS Mach-O (32/64/Fat)
                val magicBE = if (headLen >= 4) ByteBuffer.wrap(head, 0, 4).order(ByteOrder.BIG_ENDIAN).int else 0
                val machoArch = detectMachOArchitecture(magicBE, head, headLen)
                if (machoArch != null) {
                    return BinaryInspection(
                        relativePath = relativePath,
                        kind = BinaryKind.MACHO,
                        status = CompatibilityStatus.UNSUPPORTED,
                        arch = machoArch,
                        osFormat = "macOS Mach-O",
                        libc = LibcType.NONE,
                        reason = "Wrong OS: macOS Mach-O ($machoArch) cannot execute on Android arm64."
                    )
                }

                // 4. ELF (0x7F E L F)
                if (headLen >= 20 &&
                    head[0] == 0x7F.toByte() &&
                    head[1] == 'E'.code.toByte() &&
                    head[2] == 'L'.code.toByte() &&
                    head[3] == 'F'.code.toByte()
                ) {
                    return inspectElf(
                        raf = raf,
                        fileLength = fileLength,
                        relativePath = relativePath,
                        isSharedExt = relativePath.endsWith(".node", ignoreCase = true) ||
                            relativePath.endsWith(".so", ignoreCase = true) ||
                            file.name.contains(".so."),
                        bundledGlibcVersion = bundledGlibcVersion
                    )
                }

                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun detectPeArchitecture(raf: RandomAccessFile, head: ByteArray, fileLength: Long): String {
        if (head.size < 64) return "unknown"
        val peOffset = ByteBuffer.wrap(head, 60, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
        if (peOffset < 0 || peOffset + 8 > fileLength) return "unknown"
        return try {
            val sig = ByteArray(6)
            raf.seek(peOffset)
            raf.readFully(sig)
            if (sig[0] != 'P'.code.toByte() || sig[1] != 'E'.code.toByte() || sig[2] != 0.toByte() || sig[3] != 0.toByte()) {
                return "unknown"
            }
            val machine = ByteBuffer.wrap(sig, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            when (machine) {
                0x8664 -> "x86_64"
                0x014C -> "x86"
                0xAA64 -> "aarch64"
                0x01C0, 0x01C4 -> "arm32"
                else -> "pe-0x${machine.toString(16)}"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun detectMachOArchitecture(magicBE: Int, head: ByteArray, headLen: Int): String? {
        val isSingleMachO = magicBE == 0xFEEDFACE.toInt() ||
            magicBE == 0xCEFAEDFE.toInt() ||
            magicBE == 0xFEEDFACF.toInt() ||
            magicBE == 0xCFFAEDFE.toInt()
        if (isSingleMachO && headLen >= 8) {
            val little = (magicBE == 0xCEFAEDFE.toInt() || magicBE == 0xCFFAEDFE.toInt())
            val order = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            val cpuType = ByteBuffer.wrap(head, 4, 4).order(order).int
            return when (cpuType) {
                0x0100000C -> "arm64"
                0x01000007 -> "x86_64"
                0x00000007 -> "x86"
                0x0000000C -> "arm32"
                else -> "macho-0x${cpuType.toString(16)}"
            }
        }
        // Mach-O FAT / Universal header: magic 0xCAFEBABE + reasonable nfat_arch (1..16)
        // Note: Java .class files start with 0xCAFEBABE too, with minor/major version > 16 at offset 4..7.
        if (magicBE == 0xCAFEBABE.toInt() && headLen >= 16) {
            val nfatArch = ByteBuffer.wrap(head, 4, 4).order(ByteOrder.BIG_ENDIAN).int
            if (nfatArch in 1..16 && headLen >= 8 + nfatArch * 20) {
                val cpuType = ByteBuffer.wrap(head, 8, 4).order(ByteOrder.BIG_ENDIAN).int
                return when (cpuType) {
                    0x0100000C -> "universal (arm64)"
                    0x01000007 -> "universal (x86_64)"
                    else -> "universal"
                }
            }
        }
        return null
    }

    private fun inspectElf(
        raf: RandomAccessFile,
        fileLength: Long,
        relativePath: String,
        isSharedExt: Boolean,
        bundledGlibcVersion: String
    ): BinaryInspection {
        if (fileLength < 52L) {
            return BinaryInspection(
                relativePath = relativePath,
                kind = BinaryKind.ELF_EXECUTABLE,
                status = CompatibilityStatus.UNSUPPORTED,
                arch = "unknown",
                osFormat = "ELF",
                libc = LibcType.UNKNOWN,
                reason = "Truncated ELF header."
            )
        }
        val hdrLen = minOf(64L, fileLength).toInt()
        val hdr = ByteArray(hdrLen)
        raf.seek(0L)
        raf.readFully(hdr)

        val eiClass = hdr[4].toInt() and 0xFF // 1 = ELF32, 2 = ELF64
        val eiData = hdr[5].toInt() and 0xFF  // 1 = LE, 2 = BE
        val order = if (eiData == 2) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val eType = ByteBuffer.wrap(hdr, 16, 2).order(order).short.toInt() and 0xFFFF
        val eMachine = ByteBuffer.wrap(hdr, 18, 2).order(order).short.toInt() and 0xFFFF
        val arch = elfMachineName(eMachine, eiClass)
        val kind = if (isSharedExt && eType == 3) BinaryKind.ELF_SHARED_OR_NODE else BinaryKind.ELF_EXECUTABLE

        if (eiData != 1 || eiClass != 2 || eMachine != 183 || hdrLen < 64) {
            return BinaryInspection(
                relativePath = relativePath,
                kind = kind,
                status = CompatibilityStatus.UNSUPPORTED,
                arch = arch,
                osFormat = if (eiClass == 1) "ELF32" else "ELF64",
                libc = LibcType.UNKNOWN,
                reason = "Wrong architecture: $arch (${if (eiClass == 1) "32-bit" else "64-bit"} ELF); device requires aarch64 (arm64-v8a)."
            )
        }

        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = bb.getLong(32)
        val shoff = bb.getLong(40)
        val phentsize = bb.getShort(54).toInt() and 0xFFFF
        val phnum = bb.getShort(56).toInt() and 0xFFFF
        val shentsize = bb.getShort(58).toInt() and 0xFFFF
        val shnum = bb.getShort(60).toInt() and 0xFFFF

        // Parse PT_INTERP from ELF64 program headers
        var interp: String? = null
        if (phoff > 0 && phentsize >= 56 && phnum in 1..128 && phoff + phnum.toLong() * phentsize <= fileLength) {
            val phTable = ByteArray(phnum * phentsize)
            raf.seek(phoff)
            raf.readFully(phTable)
            val phBb = ByteBuffer.wrap(phTable).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until phnum) {
                val base = i * phentsize
                val pType = phBb.getInt(base)
                if (pType == 3) { // PT_INTERP
                    val pOffset = phBb.getLong(base + 8)
                    val pFilesz = phBb.getLong(base + 32)
                    if (pOffset >= 0 && pFilesz in 1L..512L && pOffset + pFilesz <= fileLength) {
                        val ibuf = ByteArray(pFilesz.toInt())
                        raf.seek(pOffset)
                        raf.readFully(ibuf)
                        interp = ibuf.toString(Charsets.UTF_8).substringBefore('\u0000').trim()
                    }
                    break
                }
            }
        }

        // Parse DT_NEEDED and .gnu.version_r (GLIBC_X.Y) from ELF64 section headers
        val dynInfo = parseElf64DynamicAndVerneed(raf, fileLength, shoff, shentsize, shnum)

        // Classify by interpreter / needed libraries / e_type
        if (interp != null) {
            if (isMuslInterp(interp)) {
                return BinaryInspection(
                    relativePath = relativePath,
                    kind = kind,
                    status = CompatibilityStatus.UNSUPPORTED,
                    arch = arch,
                    osFormat = "Linux ELF64",
                    libc = LibcType.MUSL,
                    interp = interp,
                    reason = "Requires musl dynamic loader ($interp), which is not available on Android."
                )
            }
            if (isGlibcInterp(interp)) {
                val maxGlibc = dynInfo.maxGlibcVersion
                if (maxGlibc != null && compareGlibcVersions(maxGlibc, bundledGlibcVersion) > 0) {
                    return BinaryInspection(
                        relativePath = relativePath,
                        kind = kind,
                        status = CompatibilityStatus.UNSUPPORTED,
                        arch = arch,
                        osFormat = "Linux ELF64",
                        libc = LibcType.GLIBC,
                        interp = interp,
                        requiredGlibcVersion = maxGlibc,
                        reason = "Needs newer glibc (requires GLIBC_$maxGlibc > bundled $bundledGlibcVersion)."
                    )
                }
                return BinaryInspection(
                    relativePath = relativePath,
                    kind = kind,
                    status = CompatibilityStatus.SUPPORTED_GLIBC,
                    arch = arch,
                    osFormat = "Linux ELF64",
                    libc = LibcType.GLIBC,
                    interp = interp,
                    requiredGlibcVersion = maxGlibc
                )
            }
            if (interp == "/system/bin/linker64") {
                return BinaryInspection(
                    relativePath = relativePath,
                    kind = kind,
                    status = CompatibilityStatus.SUPPORTED_BIONIC,
                    arch = arch,
                    osFormat = "Android ELF64",
                    libc = LibcType.BIONIC,
                    interp = interp
                )
            }
            return BinaryInspection(
                relativePath = relativePath,
                kind = kind,
                status = CompatibilityStatus.UNSUPPORTED,
                arch = arch,
                osFormat = "ELF64",
                libc = LibcType.UNKNOWN,
                interp = interp,
                reason = "Requires unsupported dynamic loader ($interp)."
            )
        }

        // No PT_INTERP: either static PIE (ET_DYN), static ET_EXEC, or a .node/.so shared library
        if (isSharedExt && eType == 3) {
            val hasMuslNeed = dynInfo.dtNeeded.any { it.contains("musl", ignoreCase = true) }
            if (hasMuslNeed) {
                return BinaryInspection(
                    relativePath = relativePath,
                    kind = kind,
                    status = CompatibilityStatus.UNSUPPORTED,
                    arch = arch,
                    osFormat = "Linux shared ELF64",
                    libc = LibcType.MUSL,
                    reason = "Native module links against musl (${dynInfo.dtNeeded.firstOrNull { it.contains("musl", true) }}), incompatible with Bionic Node."
                )
            }
            val hasGlibcNeed = dynInfo.dtNeeded.any {
                it == "libc.so.6" || it.startsWith("ld-linux-aarch64.so")
            } || dynInfo.maxGlibcVersion != null
            if (hasGlibcNeed) {
                val req = dynInfo.maxGlibcVersion?.let { " (GLIBC_$it)" }.orEmpty()
                return BinaryInspection(
                    relativePath = relativePath,
                    kind = kind,
                    status = CompatibilityStatus.UNSUPPORTED,
                    arch = arch,
                    osFormat = "Linux shared ELF64",
                    libc = LibcType.GLIBC,
                    requiredGlibcVersion = dynInfo.maxGlibcVersion,
                    reason = "Native Node addon links against glibc$req and cannot be dlopen'd by Bionic Node.js."
                )
            }
            return BinaryInspection(
                relativePath = relativePath,
                kind = kind,
                status = CompatibilityStatus.SUPPORTED_BIONIC,
                arch = arch,
                osFormat = "Android shared ELF64",
                libc = LibcType.BIONIC
            )
        }

        if (eType == 2) {
            return BinaryInspection(
                relativePath = relativePath,
                kind = kind,
                status = CompatibilityStatus.UNSUPPORTED,
                arch = arch,
                osFormat = "ELF64",
                libc = LibcType.STATIC_EXEC,
                reason = "Static non-PIE (ET_EXEC) ELF cannot be relocated by Android linker64 under targetSdk 34 W^X."
            )
        }

        return BinaryInspection(
            relativePath = relativePath,
            kind = kind,
            status = CompatibilityStatus.SUPPORTED_STATIC_PIE,
            arch = arch,
            osFormat = "ELF64",
            libc = LibcType.STATIC_PIE
        )
    }

    private data class Elf64DynamicInfo(
        val dtNeeded: List<String> = emptyList(),
        val maxGlibcVersion: String? = null
    )

    private fun parseElf64DynamicAndVerneed(
        raf: RandomAccessFile,
        fileLength: Long,
        shoff: Long,
        shentsize: Int,
        shnum: Int
    ): Elf64DynamicInfo {
        if (shoff <= 0 || shentsize < 64 || shnum !in 1..512) return Elf64DynamicInfo()
        val tableSize = shnum.toLong() * shentsize
        if (shoff + tableSize > fileLength || tableSize > 512 * 1024L) return Elf64DynamicInfo()

        return try {
            val shBuf = ByteArray(tableSize.toInt())
            raf.seek(shoff)
            raf.readFully(shBuf)
            val shBb = ByteBuffer.wrap(shBuf).order(ByteOrder.LITTLE_ENDIAN)

            data class Sec(val type: Int, val offset: Long, val size: Long, val link: Int)
            val secs = (0 until shnum).map { idx ->
                val base = idx * shentsize
                Sec(
                    type = shBb.getInt(base + 4),
                    offset = shBb.getLong(base + 24),
                    size = shBb.getLong(base + 32),
                    link = shBb.getInt(base + 40)
                )
            }

            fun readSectionBytes(sec: Sec, cap: Long = 2L * 1024L * 1024L): ByteArray? {
                if (sec.offset < 0 || sec.size <= 0 || sec.size > cap || sec.offset + sec.size > fileLength) return null
                return ByteArray(sec.size.toInt()).also {
                    raf.seek(sec.offset)
                    raf.readFully(it)
                }
            }

            fun readCString(strTab: ByteArray, offset: Int): String? {
                if (offset < 0 || offset >= strTab.size) return null
                var end = offset
                while (end < strTab.size && strTab[end] != 0.toByte()) end++
                return String(strTab, offset, end - offset, Charsets.UTF_8)
            }

            val dtNeeded = mutableListOf<String>()
            var maxGlibc: String? = null

            // SHT_DYNAMIC == 6
            secs.firstOrNull { it.type == 6 }?.let { dynSec ->
                val strSec = secs.getOrNull(dynSec.link)
                val dynBytes = readSectionBytes(dynSec, 512 * 1024L)
                val strBytes = strSec?.let { readSectionBytes(it) }
                if (dynBytes != null && strBytes != null) {
                    val dynBb = ByteBuffer.wrap(dynBytes).order(ByteOrder.LITTLE_ENDIAN)
                    var pos = 0
                    while (pos + 16 <= dynBytes.size) {
                        val tag = dynBb.getLong(pos)
                        val valLong = dynBb.getLong(pos + 8)
                        if (tag == 0L) break
                        if (tag == 1L && valLong in 0L..Int.MAX_VALUE.toLong()) { // DT_NEEDED
                            readCString(strBytes, valLong.toInt())?.takeIf { it.isNotBlank() }?.let {
                                dtNeeded.add(it)
                            }
                        }
                        pos += 16
                    }
                }
            }

            // SHT_GNU_verneed == 0x6ffffffe
            secs.firstOrNull { it.type == 0x6FFFFFFE }?.let { verSec ->
                val strSec = secs.getOrNull(verSec.link)
                val verBytes = readSectionBytes(verSec, 512 * 1024L)
                val strBytes = strSec?.let { readSectionBytes(it) }
                if (verBytes != null && strBytes != null) {
                    val verBb = ByteBuffer.wrap(verBytes).order(ByteOrder.LITTLE_ENDIAN)
                    var vnOff = 0
                    var guard = 0
                    while (vnOff >= 0 && vnOff + 16 <= verBytes.size && guard++ < 4096) {
                        val vnCnt = verBb.getShort(vnOff + 2).toInt() and 0xFFFF
                        val vnAux = verBb.getInt(vnOff + 8)
                        val vnNext = verBb.getInt(vnOff + 12)
                        var auxOff = if (vnAux > 0) vnOff + vnAux else -1
                        for (j in 0 until vnCnt) {
                            if (auxOff < 0 || auxOff + 16 > verBytes.size) break
                            val vnaName = verBb.getInt(auxOff + 8)
                            val vnaNext = verBb.getInt(auxOff + 12)
                            val verName = readCString(strBytes, vnaName)
                            if (verName != null && verName.startsWith("GLIBC_")) {
                                val verNum = verName.removePrefix("GLIBC_").trim()
                                if (verNum.firstOrNull()?.isDigit() == true) {
                                    if (maxGlibc == null || compareGlibcVersions(verNum, maxGlibc!!) > 0) {
                                        maxGlibc = verNum
                                    }
                                }
                            }
                            if (vnaNext <= 0) break
                            auxOff += vnaNext
                        }
                        if (vnNext <= 0) break
                        vnOff += vnNext
                    }
                }
            }

            Elf64DynamicInfo(dtNeeded = dtNeeded, maxGlibcVersion = maxGlibc)
        } catch (_: Exception) {
            Elf64DynamicInfo()
        }
    }

    internal fun compareGlibcVersions(a: String, b: String): Int {
        val partsA = a.trim().split('.').map { it.toIntOrNull() ?: 0 }
        val partsB = b.trim().split('.').map { it.toIntOrNull() ?: 0 }
        val len = maxOf(partsA.size, partsB.size)
        for (i in 0 until len) {
            val pa = partsA.getOrElse(i) { 0 }
            val pb = partsB.getOrElse(i) { 0 }
            if (pa != pb) return pa.compareTo(pb)
        }
        return 0
    }

    internal fun isGlibcInterp(interp: String?): Boolean {
        val trimmed = interp?.trim().orEmpty()
        return Regex("""(?:^|/)ld-linux-aarch64\.so(?:\.\d+)?$""").containsMatchIn(trimmed)
    }

    internal fun isMuslInterp(interp: String?): Boolean {
        val trimmed = interp?.trim().orEmpty()
        return Regex("""(?:^|/)ld-musl-[a-zA-Z0-9_]+\.so(?:\.\d+)?$""").containsMatchIn(trimmed)
    }

    internal fun elfMachineName(eMachine: Int, eiClass: Int): String = when (eMachine) {
        183 -> "aarch64"
        62 -> "x86_64"
        40 -> "arm32"
        3 -> "x86"
        243 -> if (eiClass == 2) "riscv64" else "riscv32"
        8 -> "mips"
        20, 21 -> "powerpc"
        else -> "machine-$eMachine"
    }
}
