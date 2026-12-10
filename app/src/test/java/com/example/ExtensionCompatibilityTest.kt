package com.example

import android.content.Context
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExtensionCompatibilityTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var workDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AllFilesAccessHelper.hasRequestedAllFilesAccessThisProcess = true
        AllFilesAccessHelper.externalStorageManagerOverride = { true }
        workDir = File(context.cacheDir, "ext_compat_test_${System.nanoTime()}").apply { mkdirs() }
        File(context.filesDir, "instances.json").delete()
        File(context.filesDir, "instances").deleteRecursively()
    }

    private class FakeTransport(
        private val routes: Map<String, Pair<Int, String>>,
        private val binaries: Map<String, ByteArray> = emptyMap(),
        private val failAllOffline: Boolean = false
    ) : OpenVsxClient.HttpTransport {
        val requestedUrls = mutableListOf<String>()

        override fun getText(url: String, timeoutMs: Int): String {
            requestedUrls.add(url)
            if (failAllOffline) {
                throw OpenVsxException("Offline", isOffline = true)
            }
            val entry = routes[url] ?: throw OpenVsxException("Not found", httpCode = 404)
            if (entry.first !in 200..299) {
                throw OpenVsxException("HTTP ${entry.first}", httpCode = entry.first)
            }
            return entry.second
        }

        override fun headContentLength(url: String, timeoutMs: Int): Long? =
            binaries[url]?.size?.toLong()

        override fun getBytes(url: String, timeoutMs: Int): ByteArray? = binaries[url]

        override fun downloadFile(
            url: String,
            destFile: File,
            timeoutMs: Int,
            onProgress: ((Long, Long) -> Unit)?
        ) {
            if (failAllOffline) throw OpenVsxException("Offline", isOffline = true)
            val data = binaries[url] ?: throw OpenVsxException("Missing binary $url", httpCode = 404)
            destFile.parentFile?.mkdirs()
            FileOutputStream(destFile).use { it.write(data) }
            onProgress?.invoke(data.size.toLong(), data.size.toLong())
        }
    }

    private fun openVsxDetailJson(
        namespace: String,
        name: String,
        version: String,
        targetPlatform: String?,
        downloadUrl: String,
        allVersions: Map<String, String> = emptyMap(),
        downloads: Map<String, String> = emptyMap()
    ): String {
        val obj = JSONObject().apply {
            put("namespace", namespace)
            put("name", name)
            put("displayName", name)
            put("version", version)
            if (targetPlatform != null) put("targetPlatform", targetPlatform)
            put("files", JSONObject().put("download", downloadUrl))
            if (allVersions.isNotEmpty()) {
                put("allVersions", JSONObject(allVersions))
            }
            if (downloads.isNotEmpty()) {
                put("downloads", JSONObject(downloads))
            }
        }
        return obj.toString()
    }

    private fun buildTestVsix(
        id: String,
        version: String,
        extraFiles: Map<String, ByteArray> = emptyMap()
    ): ByteArray {
        val ns = id.substringBefore('.')
        val extName = id.substringAfter('.')
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("extension/package.json"))
            val pkg = JSONObject().apply {
                put("name", extName)
                put("publisher", ns)
                put("displayName", extName)
                put("version", version)
            }.toString()
            zos.write(pkg.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            for ((rel, bytes) in extraFiles) {
                zos.putNextEntry(ZipEntry("extension/$rel"))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun buildSyntheticElf64(
        machine: Int = 183, // EM_AARCH64
        eType: Int = 3,     // ET_DYN
        interp: String? = null,
        dtNeeded: List<String> = emptyList(),
        glibcVersions: List<String> = emptyList()
    ): ByteArray {
        val ehSize = 64
        val phSize = 56
        val shSize = 64
        val interpBytes = interp?.let { (it + "\u0000").toByteArray(Charsets.UTF_8) } ?: ByteArray(0)
        val hasPh = interpBytes.isNotEmpty()
        val phOff = if (hasPh) ehSize else 0
        val phCount = if (hasPh) 1 else 0
        val interpOff = ehSize + phCount * phSize

        // Build .dynstr strings
        val strStream = ByteArrayOutputStream()
        strStream.write(0)
        val neededNameOffsets = dtNeeded.map { lib ->
            val off = strStream.size()
            strStream.write(lib.toByteArray(Charsets.UTF_8))
            strStream.write(0)
            off
        }
        val libcFileOff = strStream.size()
        if (glibcVersions.isNotEmpty()) {
            strStream.write("libc.so.6".toByteArray(Charsets.UTF_8))
            strStream.write(0)
        }
        val verNameOffsets = glibcVersions.map { ver ->
            val off = strStream.size()
            strStream.write("GLIBC_$ver".toByteArray(Charsets.UTF_8))
            strStream.write(0)
            off
        }
        val dynstrBytes = strStream.toByteArray()

        // Build SHT_DYNAMIC (16 bytes per entry)
        val dynBuf = ByteBuffer.allocate((dtNeeded.size + 1) * 16).order(ByteOrder.LITTLE_ENDIAN)
        for (nameOff in neededNameOffsets) {
            dynBuf.putLong(1L) // DT_NEEDED
            dynBuf.putLong(nameOff.toLong())
        }
        dynBuf.putLong(0L) // DT_NULL
        dynBuf.putLong(0L)
        val dynamicBytes = dynBuf.array()

        // Build SHT_GNU_verneed (1 Verneed + N Vernaux)
        val verneedBytes = if (glibcVersions.isNotEmpty()) {
            val buf = ByteBuffer.allocate(16 + glibcVersions.size * 16).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(1) // vn_version
            buf.putShort(glibcVersions.size.toShort()) // vn_cnt
            buf.putInt(libcFileOff) // vn_file
            buf.putInt(16) // vn_aux
            buf.putInt(0) // vn_next
            for (idx in glibcVersions.indices) {
                buf.putInt(0) // vna_hash
                buf.putShort(0) // vna_flags
                buf.putShort((idx + 2).toShort()) // vna_other
                buf.putInt(verNameOffsets[idx]) // vna_name
                buf.putInt(if (idx == glibcVersions.lastIndex) 0 else 16) // vna_next
            }
            buf.array()
        } else {
            ByteArray(0)
        }

        val dynstrOff = interpOff + interpBytes.size
        val dynamicOff = dynstrOff + dynstrBytes.size
        val verneedOff = dynamicOff + dynamicBytes.size
        val shOff = verneedOff + verneedBytes.size

        // Sections: 0=NULL, 1=.dynstr (SHT_STRTAB=3), 2=.dynamic (SHT_DYNAMIC=6), 3=.gnu.version_r (0x6ffffffe)
        val shNum = if (verneedBytes.isNotEmpty()) 4 else 3
        val totalSize = shOff + shNum * shSize
        val out = ByteArray(totalSize)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        // ELF64 header
        out[0] = 0x7F; out[1] = 'E'.code.toByte(); out[2] = 'L'.code.toByte(); out[3] = 'F'.code.toByte()
        out[4] = 2 // ELF64
        out[5] = 1 // LSB
        out[6] = 1 // EV_CURRENT
        bb.putShort(16, eType.toShort())
        bb.putShort(18, machine.toShort())
        bb.putInt(20, 1)
        bb.putLong(32, phOff.toLong())
        bb.putLong(40, shOff.toLong())
        bb.putShort(52, ehSize.toShort())
        bb.putShort(54, phSize.toShort())
        bb.putShort(56, phCount.toShort())
        bb.putShort(58, shSize.toShort())
        bb.putShort(60, shNum.toShort())

        if (hasPh) {
            bb.putInt(phOff, 3) // PT_INTERP
            bb.putLong(phOff + 8, interpOff.toLong())
            bb.putLong(phOff + 32, interpBytes.size.toLong())
            System.arraycopy(interpBytes, 0, out, interpOff, interpBytes.size)
        }
        System.arraycopy(dynstrBytes, 0, out, dynstrOff, dynstrBytes.size)
        System.arraycopy(dynamicBytes, 0, out, dynamicOff, dynamicBytes.size)
        if (verneedBytes.isNotEmpty()) {
            System.arraycopy(verneedBytes, 0, out, verneedOff, verneedBytes.size)
        }

        // Section 1: .dynstr (type=3)
        val s1 = shOff + shSize
        bb.putInt(s1 + 4, 3)
        bb.putLong(s1 + 24, dynstrOff.toLong())
        bb.putLong(s1 + 32, dynstrBytes.size.toLong())

        // Section 2: .dynamic (type=6, link=1)
        val s2 = shOff + 2 * shSize
        bb.putInt(s2 + 4, 6)
        bb.putLong(s2 + 24, dynamicOff.toLong())
        bb.putLong(s2 + 32, dynamicBytes.size.toLong())
        bb.putInt(s2 + 40, 1)

        if (verneedBytes.isNotEmpty()) {
            // Section 3: .gnu.version_r (type=0x6ffffffe, link=1)
            val s3 = shOff + 3 * shSize
            bb.putInt(s3 + 4, 0x6ffffffe)
            bb.putLong(s3 + 24, verneedOff.toLong())
            bb.putLong(s3 + 32, verneedBytes.size.toLong())
            bb.putInt(s3 + 40, 1)
        }
        return out
    }

    private fun buildSyntheticElf32(machine: Int = 40 /* EM_ARM */): ByteArray {
        val out = ByteArray(64)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 0x7F; out[1] = 'E'.code.toByte(); out[2] = 'L'.code.toByte(); out[3] = 'F'.code.toByte()
        out[4] = 1 // ELF32
        out[5] = 1 // LSB
        out[6] = 1
        bb.putShort(16, 3)
        bb.putShort(18, machine.toShort())
        return out
    }

    private fun buildSyntheticPe(machine: Int = 0x8664): ByteArray {
        val out = ByteArray(128)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 'M'.code.toByte(); out[1] = 'Z'.code.toByte()
        bb.putInt(60, 64)
        out[64] = 'P'.code.toByte(); out[65] = 'E'.code.toByte(); out[66] = 0; out[67] = 0
        bb.putShort(68, machine.toShort())
        return out
    }

    private fun buildSyntheticMachO(cpuType: Int = 0x0100000C): ByteArray {
        val out = ByteArray(32)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, 0xCFFAEDFE.toInt())
        bb.putInt(4, cpuType)
        return out
    }

    // 1. Open VSX Platform Selection Tests
    @Test
    fun testOpenVsxPrefersLinuxArm64OverUniversalAndAlpine() = runBlocking {
        val transport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/kilocode/kilo-code/linux-arm64" to (200 to openVsxDetailJson(
                    "kilocode", "kilo-code", "7.8.40", "linux-arm64",
                    "https://cdn.test/kilo-linux-arm64.vsix"
                )),
                "https://open-vsx.org/api/kilocode/kilo-code" to (200 to openVsxDetailJson(
                    "kilocode", "kilo-code", "7.8.40", "alpine-arm64",
                    "https://cdn.test/kilo-alpine-arm64.vsix"
                ))
            )
        )
        val client = OpenVsxClient(transport)
        val res = client.fetchDetail("kilocode", "kilo-code").getOrThrow()!!
        assertEquals("linux-arm64", res.targetPlatform)
        assertEquals("https://cdn.test/kilo-linux-arm64.vsix", res.downloadUrl)
        assertTrue(transport.requestedUrls.first().endsWith("/linux-arm64"))
    }

    @Test
    fun testOpenVsxUniversal404FallbackToPlainEndpointWithoutTargetPlatform() = runBlocking {
        val transport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/esbenp/prettier-vscode/linux-arm64" to (404 to "{}"),
                "https://open-vsx.org/api/esbenp/prettier-vscode" to (200 to openVsxDetailJson(
                    "esbenp", "prettier-vscode", "11.0.0", "universal",
                    "https://cdn.test/prettier.vsix"
                ))
            )
        )
        val client = OpenVsxClient(transport)
        val res = client.fetchDetail("esbenp", "prettier-vscode").getOrThrow()!!
        assertEquals("universal", res.targetPlatform)
        assertEquals("https://cdn.test/prettier.vsix", res.downloadUrl)
        assertEquals(
            listOf(
                "https://open-vsx.org/api/esbenp/prettier-vscode/linux-arm64",
                "https://open-vsx.org/api/esbenp/prettier-vscode"
            ),
            transport.requestedUrls
        )
    }

    @Test
    fun testOpenVsxAlpineOnlyFallbackRespectsFlagAndVersionScan() = runBlocking {
        // Case A: Only alpine-arm64 exists anywhere
        val alpineOnlyTransport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/foo/muslonly/linux-arm64" to (404 to "{}"),
                "https://open-vsx.org/api/foo/muslonly" to (200 to openVsxDetailJson(
                    "foo", "muslonly", "2.0.0", "alpine-arm64",
                    "https://cdn.test/muslonly.vsix"
                ))
            )
        )
        val alpineClient = OpenVsxClient(alpineOnlyTransport)
        val fallbackInstall = alpineClient.fetchDetail("foo", "muslonly", allowUnsupportedFallback = true).getOrThrow()
        assertNotNull(fallbackInstall)
        assertEquals("alpine-arm64", fallbackInstall?.targetPlatform)
        val strictUpdate = alpineClient.fetchDetail("foo", "muslonly", allowUnsupportedFallback = false).getOrThrow()
        assertNull("Strict update check must not offer alpine-arm64", strictUpdate)

        // Case B: Latest 2.0.0 is alpine-arm64 only, but older 1.5.0 in allVersions has linux-arm64
        val versionScanTransport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/foo/mixed/linux-arm64" to (404 to "{}"),
                "https://open-vsx.org/api/foo/mixed" to (200 to openVsxDetailJson(
                    "foo", "mixed", "2.0.0", "alpine-arm64",
                    "https://cdn.test/mixed-2.0.0-alpine.vsix",
                    allVersions = mapOf(
                        "latest" to "https://open-vsx.org/api/foo/mixed/2.0.0",
                        "2.0.0" to "https://open-vsx.org/api/foo/mixed/2.0.0",
                        "1.5.0" to "https://open-vsx.org/api/foo/mixed/1.5.0"
                    )
                )),
                "https://open-vsx.org/api/foo/mixed/linux-arm64/1.5.0" to (200 to openVsxDetailJson(
                    "foo", "mixed", "1.5.0", "linux-arm64",
                    "https://cdn.test/mixed-1.5.0-linux-arm64.vsix"
                ))
            )
        )
        val pickedOlder = OpenVsxClient(versionScanTransport)
            .fetchDetail("foo", "mixed", allowUnsupportedFallback = false)
            .getOrThrow()!!
        assertEquals("1.5.0", pickedOlder.version)
        assertEquals("linux-arm64", pickedOlder.targetPlatform)
    }

    @Test
    fun testTargetPlatformNormalizationNeverReturnsUndefined() {
        assertNull(OpenVsxClient.normalizeTargetPlatform(null))
        assertNull(OpenVsxClient.normalizeTargetPlatform(""))
        assertNull(OpenVsxClient.normalizeTargetPlatform("undefined"))
        assertNull(OpenVsxClient.normalizeTargetPlatform("UNDEFINED"))
        assertNull(OpenVsxClient.normalizeTargetPlatform("null"))
        assertEquals("linux-arm64", OpenVsxClient.normalizeTargetPlatform("LINUX-ARM64"))
        assertTrue(OpenVsxClient.isSupportedTargetPlatform("linux-arm64"))
        assertTrue(OpenVsxClient.isSupportedTargetPlatform("universal"))
        assertTrue(OpenVsxClient.isUnsupportedTargetPlatform("alpine-arm64"))
        assertTrue(OpenVsxClient.isUnsupportedTargetPlatform("linux-x64"))
        assertFalse(OpenVsxClient.isUnsupportedTargetPlatform(null))
    }

    // 2. ELF & Binary Classification Tests
    @Test
    fun testBinaryClassificationAcrossElfPeMachOShebangAndGlibcVersion() {
        val sampleDir = File(workDir, "binaries").apply { mkdirs() }

        val glibcOk = File(sampleDir, "kilo").apply {
            writeBytes(buildSyntheticElf64(interp = "/lib/ld-linux-aarch64.so.1", glibcVersions = listOf("2.34", "2.17")))
        }
        val glibcTooNew = File(sampleDir, "newtool").apply {
            writeBytes(buildSyntheticElf64(interp = "/lib/ld-linux-aarch64.so.1", glibcVersions = listOf("2.99")))
        }
        val muslBin = File(sampleDir, "musltool").apply {
            writeBytes(buildSyntheticElf64(interp = "/lib/ld-musl-aarch64.so.1"))
        }
        val bionicBin = File(sampleDir, "bionictool").apply {
            writeBytes(buildSyntheticElf64(interp = "/system/bin/linker64"))
        }
        val staticPie = File(sampleDir, "staticpie").apply {
            writeBytes(buildSyntheticElf64(eType = 3, interp = null))
        }
        val staticExec = File(sampleDir, "staticexec").apply {
            writeBytes(buildSyntheticElf64(eType = 2, interp = null))
        }
        val x8664Elf = File(sampleDir, "x64tool").apply {
            writeBytes(buildSyntheticElf64(machine = 62, interp = "/lib64/ld-linux-x86-64.so.2"))
        }
        val arm32Elf = File(sampleDir, "arm32tool").apply {
            writeBytes(buildSyntheticElf32(machine = 40))
        }
        val winPe = File(sampleDir, "tool.exe").apply {
            writeBytes(buildSyntheticPe(0x8664))
        }
        val macMachO = File(sampleDir, "tool-darwin").apply {
            writeBytes(buildSyntheticMachO(0x0100000C))
        }
        val scriptSh = File(sampleDir, "helper.sh").apply {
            writeText("#!/usr/bin/env node\nconsole.log('ok');\n")
        }

        val rGlibcOk = ExtensionBinaryCompatibility.inspectBinaryFile(glibcOk)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.SUPPORTED_GLIBC, rGlibcOk.status)
        assertEquals(ExtensionBinaryCompatibility.LibcType.GLIBC, rGlibcOk.libc)
        assertEquals("2.34", rGlibcOk.requiredGlibcVersion)

        val rGlibcNew = ExtensionBinaryCompatibility.inspectBinaryFile(glibcTooNew)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED, rGlibcNew.status)
        assertEquals("2.99", rGlibcNew.requiredGlibcVersion)
        assertTrue(rGlibcNew.reason!!.lowercase().contains("needs newer glibc"))

        val rMusl = ExtensionBinaryCompatibility.inspectBinaryFile(muslBin)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED, rMusl.status)
        assertEquals(ExtensionBinaryCompatibility.LibcType.MUSL, rMusl.libc)

        val rBionic = ExtensionBinaryCompatibility.inspectBinaryFile(bionicBin)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.SUPPORTED_BIONIC, rBionic.status)
        assertEquals(ExtensionBinaryCompatibility.LibcType.BIONIC, rBionic.libc)

        val rPie = ExtensionBinaryCompatibility.inspectBinaryFile(staticPie)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.SUPPORTED_STATIC_PIE, rPie.status)
        assertEquals(ExtensionBinaryCompatibility.LibcType.STATIC_PIE, rPie.libc)

        val rStaticExec = ExtensionBinaryCompatibility.inspectBinaryFile(staticExec)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED, rStaticExec.status)
        assertEquals(ExtensionBinaryCompatibility.LibcType.STATIC_EXEC, rStaticExec.libc)

        val rX64 = ExtensionBinaryCompatibility.inspectBinaryFile(x8664Elf)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED, rX64.status)
        assertEquals("x86_64", rX64.arch)

        val rArm32 = ExtensionBinaryCompatibility.inspectBinaryFile(arm32Elf)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED, rArm32.status)
        assertEquals("arm32", rArm32.arch)

        val rPe = ExtensionBinaryCompatibility.inspectBinaryFile(winPe)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED, rPe.status)
        assertEquals(ExtensionBinaryCompatibility.BinaryKind.WINDOWS_PE, rPe.kind)

        val rMacho = ExtensionBinaryCompatibility.inspectBinaryFile(macMachO)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED, rMacho.status)
        assertEquals(ExtensionBinaryCompatibility.BinaryKind.MACHO, rMacho.kind)

        val rScript = ExtensionBinaryCompatibility.inspectBinaryFile(scriptSh)!!
        assertEquals(ExtensionBinaryCompatibility.CompatibilityStatus.SUPPORTED_SCRIPT, rScript.status)
        assertEquals(ExtensionBinaryCompatibility.BinaryKind.SHEBANG_SCRIPT, rScript.kind)
    }

    @Test
    fun testUniversalExtensionWithMuslBinaryIsFlaggedAndCacheInvalidates() {
        val extDir = File(workDir, "pub.universal-1.0.0").apply { mkdirs() }
        val pkg = File(extDir, "package.json").apply {
            writeText("""{"name":"universal","publisher":"pub","version":"1.0.0"}""")
        }
        val binDir = File(extDir, "bin").apply { mkdirs() }
        val helper = File(binDir, "helper").apply {
            writeBytes(buildSyntheticElf64(interp = "/lib/ld-musl-aarch64.so.1"))
        }

        val first = ExtensionBinaryCompatibility.scanExtensionDirectory(
            extensionDir = extDir,
            extensionId = "pub.universal",
            version = "1.0.0",
            recordedTargetPlatform = "universal"
        )
        assertTrue(first.hasUnsupportedNativeBinary)
        assertFalse(first.isCompatible)
        assertEquals("bin/helper", first.primaryIssue?.relativePath)
        val cacheFile = File(extDir, ".vscodium-compat-cache.json")
        assertTrue(cacheFile.exists())

        // Replace binary without updating package.json version; cache hits for identical mtimes
        helper.writeBytes(buildSyntheticElf64(interp = "/lib/ld-linux-aarch64.so.1", glibcVersions = listOf("2.34")))
        val cachedHit = ExtensionBinaryCompatibility.scanExtensionDirectory(
            extensionDir = extDir,
            extensionId = "pub.universal",
            version = "1.0.0",
            recordedTargetPlatform = "universal"
        )
        assertTrue("Unchanged mtimes & version should return cached report", cachedHit.hasUnsupportedNativeBinary)

        // Updating package.json mtime invalidates cache
        pkg.setLastModified(pkg.lastModified() + 5000L)
        val rescanned = ExtensionBinaryCompatibility.scanExtensionDirectory(
            extensionDir = extDir,
            extensionId = "pub.universal",
            version = "1.0.0",
            recordedTargetPlatform = "universal"
        )
        assertFalse("Updated package.json mtime must invalidate compat cache", rescanned.hasUnsupportedNativeBinary)
        assertTrue(rescanned.isCompatible)
    }

    // 3. ExtensionInstaller & Migration Tests
    @Test
    fun testInstallVsixWritesRealTargetPlatformNeverUndefinedAndMigratesLegacyBrokenBuild() = runBlocking {
        val extDir = File(workDir, "extensions").apply { mkdirs() }
        val tmpDir = File(workDir, "tmp").apply { mkdirs() }

        // Seed an old broken kilocode install whose extensions.json has targetPlatform="undefined" and a musl binary
        val brokenDir = File(extDir, "kilocode.kilo-code-7.8.40").apply { mkdirs() }
        File(brokenDir, "package.json").writeText(
            """{"name":"kilo-code","publisher":"kilocode","displayName":"Kilo Code","version":"7.8.40"}"""
        )
        File(brokenDir, "bin").mkdirs()
        File(brokenDir, "bin/kilo").writeBytes(buildSyntheticElf64(interp = "/lib/ld-musl-aarch64.so.1"))

        val regArr = JSONArray().put(
            JSONObject().apply {
                put("identifier", JSONObject().put("id", "kilocode.kilo-code"))
                put("version", "7.8.40")
                put("relativeLocation", brokenDir.name)
                put("metadata", JSONObject().apply {
                    put("id", "kilocode.kilo-code")
                    put("publisherDisplayName", "kilocode")
                    put("targetPlatform", "undefined")
                })
            }
        )
        File(extDir, "extensions.json").writeText(regArr.toString())

        // Also verify clean pure-JS extension with "undefined" gets repaired without re-downloading
        val pureJsDir = File(extDir, "esbenp.prettier-vscode-11.0.0").apply { mkdirs() }
        File(pureJsDir, "package.json").writeText(
            """{"name":"prettier-vscode","publisher":"esbenp","displayName":"Prettier","version":"11.0.0"}"""
        )
        val regArr2 = JSONArray(File(extDir, "extensions.json").readText()).put(
            JSONObject().apply {
                put("identifier", JSONObject().put("id", "esbenp.prettier-vscode"))
                put("version", "11.0.0")
                put("relativeLocation", pureJsDir.name)
                put("metadata", JSONObject().apply {
                    put("id", "esbenp.prettier-vscode")
                    put("targetPlatform", "undefined")
                })
            }
        )
        File(extDir, "extensions.json").writeText(regArr2.toString())

        val glibcVsix = buildTestVsix(
            id = "kilocode.kilo-code",
            version = "7.8.40",
            extraFiles = mapOf(
                "bin/kilo" to buildSyntheticElf64(interp = "/lib/ld-linux-aarch64.so.1", glibcVersions = listOf("2.34"))
            )
        )
        val transport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/kilocode/kilo-code/linux-arm64" to (200 to openVsxDetailJson(
                    "kilocode", "kilo-code", "7.8.40", "linux-arm64",
                    "https://cdn.test/kilo-7.8.40-linux-arm64.vsix"
                )),
                "https://open-vsx.org/api/esbenp/prettier-vscode/linux-arm64" to (404 to "{}"),
                "https://open-vsx.org/api/esbenp/prettier-vscode" to (200 to openVsxDetailJson(
                    "esbenp", "prettier-vscode", "11.0.0", "universal",
                    "https://cdn.test/prettier.vsix"
                ))
            ),
            binaries = mapOf("https://cdn.test/kilo-7.8.40-linux-arm64.vsix" to glibcVsix)
        )
        val client = OpenVsxClient(transport)

        val instance = InstanceRecord(
            id = "inst-migrate",
            name = "MigrateTest",
            extensionsManifest = listOf(
                ManagedExtension(id = "kilocode.kilo-code", version = "7.8.40", enabled = false, name = "Kilo Code"),
                ManagedExtension(id = "esbenp.prettier-vscode", version = "11.0.0", enabled = true, name = "Prettier")
            ),
            trustWorkspaceAutomatically = false
        )

        val result = ExtensionInstaller.reconcile(
            context = context,
            instance = instance,
            extensionsDir = extDir,
            tmpDir = tmpDir,
            openVsxClient = client,
            persistToStore = false
        )
        assertTrue(result is ExtensionInstaller.ReconcileResult.Success)
        val updated = (result as ExtensionInstaller.ReconcileResult.Success).updatedRecord
        assertFalse("Trust setting must be preserved", updated.trustWorkspaceAutomatically)

        val kiloEntry = updated.extensionsManifest.first { it.id == "kilocode.kilo-code" }
        assertEquals("linux-arm64", kiloEntry.targetPlatform)
        assertFalse("Disabled state must be preserved during auto-migration", kiloEntry.enabled)

        val regText = File(extDir, "extensions.json").readText()
        assertFalse("extensions.json must never contain literal \"undefined\"", regText.contains("\"undefined\""))

        val scanned = ExtensionSyncManager.scanExtensionsFolder(extDir)
        val kiloDisk = scanned.first { it.id.equals("kilocode.kilo-code", ignoreCase = true) }
        assertEquals("linux-arm64", kiloDisk.targetPlatform)
        assertFalse(kiloDisk.compatibility!!.hasUnsupportedNativeBinary)

        val prettierDisk = scanned.first { it.id.equals("esbenp.prettier-vscode", ignoreCase = true) }
        assertEquals("universal", prettierDisk.targetPlatform)
    }

    // 4. HubViewModel + UI + IPC Tests
    @Test
    fun testViewModelReinstallPreservesStateAndUpdateCheckRejectsAlpine() {
        val transport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/kilocode/kilo-code/linux-arm64" to (404 to "{}"),
                "https://open-vsx.org/api/kilocode/kilo-code" to (200 to openVsxDetailJson(
                    "kilocode", "kilo-code", "7.9.0", "alpine-arm64",
                    "https://cdn.test/kilo-7.9.0-alpine.vsix"
                ))
            )
        )
        val client = OpenVsxClient(transport)
        val vm = HubViewModel(openVsxClient = client, searchDebounceMs = 0L)

        val saved = InstanceRecord(
            id = java.util.UUID.randomUUID().toString(),
            name = "VMTest",
            trustWorkspaceAutomatically = false,
            extensionsManifest = listOf(
                ManagedExtension(
                    id = "kilocode.kilo-code",
                    version = "7.8.40",
                    enabled = true,
                    name = "Kilo Code"
                )
            )
        )
        InstanceStore.saveInstance(context, saved)
        vm.openEditEditor(context, saved)
        vm.onToggleExtensionEnabled("kilocode.kilo-code", false)

        val fakeCandidate = OpenVsxSearchResult(
            id = "kilocode.kilo-code",
            namespace = "kilocode",
            name = "kilo-code",
            displayName = "Kilo Code",
            version = "7.8.40",
            iconUrl = null,
            downloadUrl = "https://cdn.test/kilo-linux.vsix",
            sizeBytes = 1024L,
            targetPlatform = "linux-arm64"
        )
        val brokenDisk = ExtensionSyncManager.DiskInstalledExtension(
            id = "kilocode.kilo-code",
            publisher = "kilocode",
            name = "kilo-code",
            displayName = "Kilo Code",
            version = "7.8.40",
            description = "",
            license = null,
            repositoryUrl = null,
            sizeBytes = 1024L,
            folder = File(workDir, "dummy"),
            localIconFile = null,
            localReadmeFile = null,
            enabled = false,
            targetPlatform = "alpine-arm64",
            compatibility = ExtensionBinaryCompatibility.ExtensionCompatibilityReport(
                extensionId = "kilocode.kilo-code",
                version = "7.8.40",
                recordedTargetPlatform = "alpine-arm64",
                binaries = listOf(
                    ExtensionBinaryCompatibility.BinaryInspection(
                        relativePath = "bin/kilo",
                        kind = ExtensionBinaryCompatibility.BinaryKind.ELF_EXECUTABLE,
                        status = ExtensionBinaryCompatibility.CompatibilityStatus.UNSUPPORTED,
                        arch = "aarch64",
                        osFormat = "Linux ELF64",
                        libc = ExtensionBinaryCompatibility.LibcType.MUSL,
                        interp = "/lib/ld-musl-aarch64.so.1",
                        reason = "Requires musl dynamic loader"
                    )
                )
            )
        )

        // Check update scoped to compatible platforms skips 7.9.0 alpine-arm64
        vm.openExtensionDetail("kilocode.kilo-code")
        vm.checkForExtensionUpdate("kilocode.kilo-code")
        val updateDeadline = System.currentTimeMillis() + 3000L
        while (vm.editorState.value?.isCheckingUpdate == true && System.currentTimeMillis() < updateDeadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(10L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull("Alpine-only newer update must not be offered", vm.editorState.value?.detailUpdateResult)

        // Verify real probeReinstallCandidatesForDisk -> UI badge & one-tap reinstall button -> reinstallCompatibleExtension
        val probeTransport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/kilocode/kilo-code/linux-arm64" to (200 to openVsxDetailJson(
                    "kilocode", "kilo-code", "7.8.40", "linux-arm64",
                    "https://cdn.test/kilo-linux.vsix"
                ))
            )
        )
        val vm2 = HubViewModel(openVsxClient = OpenVsxClient(probeTransport), searchDebounceMs = 0L)
        vm2.openEditEditor(context, saved)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(50, java.util.concurrent.TimeUnit.MILLISECONDS)
        vm2.onToggleExtensionEnabled("kilocode.kilo-code", false)
        vm2.applyDiskAndIpcSnapshot(saved.id, listOf(brokenDisk), emptyList())
        val probeDeadline = System.currentTimeMillis() + 3000L
        while (!vm2.editorState.value!!.reinstallCandidates.containsKey("kilocode.kilo-code") &&
            System.currentTimeMillis() < probeDeadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(10L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm2.editorState.value!!.reinstallCandidates.containsKey("kilocode.kilo-code"))

        ActivityScenario.launch(HubActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    HubTheme(darkTheme = true) {
                        val uiState = vm2.editorState.value!!
                        ExtensionsManagerScreen(
                            state = uiState,
                            onBack = {},
                            onSelectTab = {},
                            onSearchQueryChanged = {},
                            onRetryBrowse = {},
                            onLoadMoreBrowse = {},
                            onInstallSearchResult = {},
                            onAddManualExtension = {},
                            onToggleExtensionEnabled = { _, _ -> },
                            onRequestDeleteExtension = {},
                            onConfirmDeleteExtension = {},
                            onDismissDeleteExtension = {},
                            onOpenDetail = {},
                            onCloseDetail = {},
                            onRetryDetail = {},
                            onCheckForUpdate = {},
                            onApplyUpdate = {},
                            onLoadIcon = { _, cb -> cb(null) },
                            onReinstallCompatible = vm2::reinstallCompatibleExtension
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("ext_mgr_unsupported_badge_kilocode.kilo-code", useUnmergedTree = true)
                .assertIsDisplayed()
            composeRule.onNodeWithTag("ext_mgr_reinstall_button_kilocode.kilo-code", useUnmergedTree = true)
                .assertIsDisplayed()
                .performClick()
        }

        val afterQueue = vm2.editorState.value!!.selectedExtensions.first {
            ExtensionSyncManager.baseIdLower(it.id) == "kilocode.kilo-code"
        }
        assertTrue(afterQueue.forceReinstall)
        assertFalse("Disabled state must remain false when queuing reinstall", afterQueue.enabled)
        assertEquals("linux-arm64", afterQueue.targetPlatform)
    }

    @Test
    fun testFolderPickerIpcParsesNativeExecErrorRequest() {
        val ipc = FolderPickerIpc(File(workDir, "ipc")) { }
        val payload = JSONObject().apply {
            put("id", "err_1")
            put("action", FolderPickerIpc.ACTION_NATIVE_EXEC_ERROR)
            put("file", "/data/user/0/com.example/files/extensions/foo.bar-1.0.0/bin/tool")
            put("arch", "x86_64")
            put("osFormat", "ELF64")
            put("libc", "glibc")
            put("interp", "/lib64/ld-linux-x86-64.so.2")
            put("reason", "Wrong architecture: x86_64 (ELF64) cannot run on aarch64.")
            put("supported", ExtensionBinaryCompatibility.SUPPORTED_SUMMARY)
            put("extensionId", "foo.bar-1.0.0")
            put("message", "Cannot execute native binary")
        }.toString()
        val parsed = ipc.parseNativeExecErrorRequest(payload)!!
        assertEquals("x86_64", parsed.arch)
        assertEquals("foo.bar-1.0.0", parsed.extensionId)
        assertEquals("/lib64/ld-linux-x86-64.so.2", parsed.interp)
    }

    @Test
    fun testImmediateReinstallUpdatesDiskStoreAndNavigatingBack() {
        val saved = InstanceRecord(
            id = java.util.UUID.randomUUID().toString(),
            name = "ReinstallNow",
            extensionsManifest = listOf(
                ManagedExtension(
                    id = "kilocode.kilo-code",
                    version = "7.8.40",
                    enabled = true,
                    name = "Kilo Code",
                    targetPlatform = "alpine-arm64"
                )
            )
        )
        InstanceStore.saveInstance(context, saved)
        val paths = InstanceStore.resolvePaths(context, saved)

        val brokenVsixFile = File(workDir, "broken-kilo.vsix").apply {
            writeBytes(
                buildTestVsix(
                    id = "kilocode.kilo-code",
                    version = "7.8.40",
                    extraFiles = mapOf(
                        "bin/kilo" to buildSyntheticElf64(interp = "/lib/ld-musl-aarch64.so.1")
                    )
                )
            )
        }
        ExtensionInstaller.installVsixFromFile(
            vsixFile = brokenVsixFile,
            extensionsDir = paths.extensionsDir,
            fallbackId = "kilocode.kilo-code",
            fallbackVersion = "7.8.40",
            targetPlatform = "alpine-arm64"
        )

        val compatibleVsixBytes = buildTestVsix(
            id = "kilocode.kilo-code",
            version = "7.8.41",
            extraFiles = mapOf(
                "bin/kilo" to buildSyntheticElf64(interp = "/system/bin/linker64")
            )
        )
        val transport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/kilocode/kilo-code/linux-arm64" to (200 to openVsxDetailJson(
                    "kilocode", "kilo-code", "7.8.41", "linux-arm64",
                    "https://cdn.test/kilo-7.8.41-linux.vsix"
                )),
                "https://open-vsx.org/api/kilocode/kilo-code" to (200 to openVsxDetailJson(
                    "kilocode", "kilo-code", "7.8.41", "linux-arm64",
                    "https://cdn.test/kilo-7.8.41-linux.vsix"
                ))
            ),
            binaries = mapOf("https://cdn.test/kilo-7.8.41-linux.vsix" to compatibleVsixBytes)
        )
        val vm = HubViewModel(openVsxClient = OpenVsxClient(transport), searchDebounceMs = 0L)
        vm.openEditEditor(context, saved)
        vm.openExtensionsManager(context)

        val probeDeadline = System.currentTimeMillis() + 5000L
        while (!vm.editorState.value!!.reinstallCandidates.containsKey("kilocode.kilo-code") &&
            System.currentTimeMillis() < probeDeadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(10L)
        }
        assertTrue(vm.editorState.value!!.reinstallCandidates.containsKey("kilocode.kilo-code"))

        vm.openExtensionDetail("kilocode.kilo-code")
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(50, java.util.concurrent.TimeUnit.MILLISECONDS)

        ActivityScenario.launch(HubActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    HubTheme(darkTheme = true) {
                        val uiState by vm.editorState.collectAsState()
                        uiState?.let { activeState ->
                            ExtensionsManagerScreen(
                                state = activeState,
                                onBack = vm::closeExtensionsManager,
                                onSelectTab = vm::selectExtensionsManagerTab,
                                onSearchQueryChanged = {},
                                onRetryBrowse = {},
                                onLoadMoreBrowse = {},
                                onInstallSearchResult = {},
                                onAddManualExtension = {},
                                onToggleExtensionEnabled = { _, _ -> },
                                onRequestDeleteExtension = {},
                                onConfirmDeleteExtension = {},
                                onDismissDeleteExtension = {},
                                onOpenDetail = vm::openExtensionDetail,
                                onCloseDetail = vm::closeExtensionDetail,
                                onRetryDetail = {},
                                onCheckForUpdate = {},
                                onApplyUpdate = {},
                                onLoadIcon = { _, cb -> cb(null) },
                                onReinstallCompatible = { extId -> vm.reinstallCompatibleExtension(extId, context) }
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("ext_detail_unsupported_badge", useUnmergedTree = true)
                .assertIsDisplayed()
            composeRule.onNodeWithTag("ext_detail_reinstall_button", useUnmergedTree = true)
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()

            val installDeadline = System.currentTimeMillis() + 5000L
            while ((vm.editorState.value?.reinstallingExtensionIds?.contains("kilocode.kilo-code") == true ||
                    vm.editorState.value?.detailDiskExtension?.version != "7.8.41") &&
                System.currentTimeMillis() < installDeadline
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(10L)
            }
            composeRule.waitForIdle()

            val afterDetail = vm.editorState.value!!
            assertEquals("7.8.41", afterDetail.detailDiskExtension?.version)
            assertEquals("linux-arm64", afterDetail.detailDiskExtension?.targetPlatform)
            assertFalse(afterDetail.detailDiskExtension?.compatibility?.hasUnsupportedNativeBinary == true)
            assertFalse(afterDetail.reinstallCandidates.containsKey("kilocode.kilo-code"))
            assertNull(afterDetail.reinstallErrors["kilocode.kilo-code"])

            val entry = afterDetail.selectedExtensions.first {
                ExtensionSyncManager.baseIdLower(it.id) == "kilocode.kilo-code"
            }
            assertFalse(entry.forceReinstall)
            assertTrue(entry.isInstalled)
            assertEquals("7.8.41", entry.version)
            assertEquals("linux-arm64", entry.targetPlatform)
            assertFalse("Immediate reinstall persisted changes; discard dialog should not appear", afterDetail.hasUnsavedChanges())

            val persisted = InstanceStore.findById(context, saved.id)!!
            val persistedExt = persisted.effectiveManifest().first { it.baseIdLower() == "kilocode.kilo-code" }
            assertEquals("7.8.41", persistedExt.version)
            assertEquals("linux-arm64", persistedExt.targetPlatform)
            assertFalse(persistedExt.forceReinstall)

            // Navigate back to the Installed tab and confirm stale badge/button do not reappear
            composeRule.onNodeWithTag("ext_detail_back_button", useUnmergedTree = true)
                .performClick()
            composeRule.waitForIdle()

            assertNull(vm.editorState.value?.detailExtensionId)
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("ext_mgr_unsupported_badge_kilocode.kilo-code", useUnmergedTree = true)
                    .fetchSemanticsNodes().size
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("ext_mgr_reinstall_queued_kilocode.kilo-code", useUnmergedTree = true)
                    .fetchSemanticsNodes().size
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("ext_mgr_reinstall_button_kilocode.kilo-code", useUnmergedTree = true)
                    .fetchSemanticsNodes().size
            )
        }
    }

    @Test
    fun testReinstallStillIncompatibleSuppressesLoopAndShowsError() {
        val saved = InstanceRecord(
            id = java.util.UUID.randomUUID().toString(),
            name = "ReinstallStillBroken",
            extensionsManifest = listOf(
                ManagedExtension(
                    id = "acme.native",
                    version = "1.0.0",
                    enabled = true,
                    name = "Acme Native",
                    targetPlatform = "alpine-arm64"
                )
            )
        )
        InstanceStore.saveInstance(context, saved)
        val paths = InstanceStore.resolvePaths(context, saved)

        val brokenVsixBytes = buildTestVsix(
            id = "acme.native",
            version = "1.0.0",
            extraFiles = mapOf(
                "bin/helper" to buildSyntheticElf64(interp = "/lib/ld-musl-aarch64.so.1")
            )
        )
        val brokenFile = File(workDir, "acme-broken.vsix").apply { writeBytes(brokenVsixBytes) }
        ExtensionInstaller.installVsixFromFile(
            vsixFile = brokenFile,
            extensionsDir = paths.extensionsDir,
            fallbackId = "acme.native",
            fallbackVersion = "1.0.0",
            targetPlatform = "alpine-arm64"
        )

        val transport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/acme/native/linux-arm64" to (200 to openVsxDetailJson(
                    "acme", "native", "1.0.0", "linux-arm64",
                    "https://cdn.test/acme-linux.vsix"
                ))
            ),
            binaries = mapOf("https://cdn.test/acme-linux.vsix" to brokenVsixBytes)
        )
        val vm = HubViewModel(openVsxClient = OpenVsxClient(transport), searchDebounceMs = 0L)
        vm.openEditEditor(context, saved)

        val probeDeadline = System.currentTimeMillis() + 5000L
        while (!vm.editorState.value!!.reinstallCandidates.containsKey("acme.native") &&
            System.currentTimeMillis() < probeDeadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(10L)
        }
        assertTrue(vm.editorState.value!!.reinstallCandidates.containsKey("acme.native"))

        vm.reinstallCompatibleExtension("acme.native", context)
        val reinstallDeadline = System.currentTimeMillis() + 5000L
        while (vm.editorState.value!!.reinstallingExtensionIds.contains("acme.native") &&
            System.currentTimeMillis() < reinstallDeadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(10L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)

        val state = vm.editorState.value!!
        assertTrue("Still-broken build must suppress repeat candidate offers", "acme.native" in state.suppressedReinstallKeys)
        assertFalse("Candidate must be cleared after broken reinstall", "acme.native" in state.reinstallCandidates)
        assertNotNull("User should see why reinstall remained incompatible", state.reinstallErrors["acme.native"])

        // Triggering another disk refresh must not re-add the suppressed candidate
        vm.refreshDiskExtensions(context)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse("acme.native" in vm.editorState.value!!.reinstallCandidates)
    }

    @Test
    fun testProbeSkipsSameVersionAndPlatformWhenNativeBinaryBroken() {
        val saved = InstanceRecord(
            id = java.util.UUID.randomUUID().toString(),
            name = "SamePlatformBroken",
            extensionsManifest = listOf(
                ManagedExtension(
                    id = "acme.same",
                    version = "2.0.0",
                    enabled = true,
                    name = "Acme Same",
                    targetPlatform = "linux-arm64"
                )
            )
        )
        InstanceStore.saveInstance(context, saved)
        val paths = InstanceStore.resolvePaths(context, saved)

        val brokenFile = File(workDir, "acme-same.vsix").apply {
            writeBytes(
                buildTestVsix(
                    id = "acme.same",
                    version = "2.0.0",
                    extraFiles = mapOf(
                        "bin/tool" to buildSyntheticElf64(interp = "/lib/ld-musl-aarch64.so.1")
                    )
                )
            )
        }
        ExtensionInstaller.installVsixFromFile(
            vsixFile = brokenFile,
            extensionsDir = paths.extensionsDir,
            fallbackId = "acme.same",
            fallbackVersion = "2.0.0",
            targetPlatform = "linux-arm64"
        )

        val transport = FakeTransport(
            routes = mapOf(
                "https://open-vsx.org/api/acme/same/linux-arm64" to (200 to openVsxDetailJson(
                    "acme", "same", "2.0.0", "linux-arm64",
                    "https://cdn.test/acme-same-2.0.0-linux.vsix"
                ))
            )
        )
        val vm = HubViewModel(openVsxClient = OpenVsxClient(transport), searchDebounceMs = 0L)
        vm.openEditEditor(context, saved)
        val deadline = System.currentTimeMillis() + 500L
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(10L)
        }
        assertFalse(
            "Same version + same targetPlatform must not be suggested for reinstall",
            vm.editorState.value!!.reinstallCandidates.containsKey("acme.same")
        )
    }
}
