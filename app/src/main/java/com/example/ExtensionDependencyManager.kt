package com.example

import android.content.Context
import android.util.Log
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Resolves and installs pure-JS Node packages, CLI wrappers, and pure-Python packages
 * required by VSCodium extensions or workspace tooling.
 *
 * Google Play Policy:
 * - Never downloads or executes external `.dex`, `.jar`, `.so`, `.node`, `.exe`, `.dll`, or ELF binaries.
 * - Rejects npm tarballs containing native binaries before promoting files into VSCODIUM_DEPS_DIR.
 * - Uses bundled `libt_python3.so -m pip install --only-binary=:none:` for Python deps and prunes any native files.
 */
object ExtensionDependencyManager {
    private const val TAG = "ExtDepManager"
    private const val NPM_REGISTRY_BASE = "https://registry.npmjs.org"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val MAX_TARBALL_BYTES = 40L * 1024L * 1024L
    private const val MAX_AUTO_DEPS = 16

    enum class DepKind {
        NODE_PACKAGE,
        PYTHON_PACKAGE,
        CLI_TOOL,
        NATIVE_GUIDANCE
    }

    data class DepRequirement(
        val kind: DepKind,
        val name: String,
        val versionSpec: String = "",
        val source: String = "",
        val reason: String = ""
    )

    data class DependencyPlan(
        val nodePackages: List<DepRequirement> = emptyList(),
        val pythonPackages: List<DepRequirement> = emptyList(),
        val cliTools: List<DepRequirement> = emptyList(),
        val nativeGuidance: List<DepRequirement> = emptyList()
    ) {
        val isEmpty: Boolean
            get() = nodePackages.isEmpty() && pythonPackages.isEmpty() && cliTools.isEmpty() && nativeGuidance.isEmpty()

        val totalInstallableCount: Int
            get() = nodePackages.size + pythonPackages.size + cliTools.size
    }

    data class DependencyInstallSummary(
        val installed: List<String> = emptyList(),
        val alreadyPresent: List<String> = emptyList(),
        val skippedUnsupported: List<String> = emptyList(),
        val failed: List<String> = emptyList(),
        val guidanceMessages: List<String> = emptyList()
    )

    sealed class MissingDepOutcome {
        data class Installed(val packageName: String, val kind: DepKind, val message: String) : MissingDepOutcome()
        data class AlreadyPresent(val packageName: String, val kind: DepKind, val message: String) : MissingDepOutcome()
        data class Unsupported(val packageName: String, val message: String) : MissingDepOutcome()
        data class Failed(val packageName: String, val message: String) : MissingDepOutcome()
    }

    sealed class NpmInstallResult {
        data class Installed(val packageName: String, val version: String, val binCommands: List<String>) : NpmInstallResult()
        data class AlreadyPresent(val packageName: String) : NpmInstallResult()
        data class RejectedNativeBinary(val packageName: String, val entryPath: String, val reason: String) : NpmInstallResult()
        data class Failed(val packageName: String, val reason: String) : NpmInstallResult()
    }

    interface HttpFetcher {
        fun getText(url: String): String?
        fun downloadToFile(url: String, destFile: File, maxBytes: Long = MAX_TARBALL_BYTES): Boolean
    }

    object DefaultHttpFetcher : HttpFetcher {
        override fun getText(url: String): String? {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "VSCodium-Android/1.0")
            }
            return try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            } finally {
                conn.disconnect()
            }
        }

        override fun downloadToFile(url: String, destFile: File, maxBytes: Long): Boolean {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "VSCodium-Android/1.0")
            }
            return try {
                if (conn.responseCode !in 200..299) return false
                destFile.parentFile?.mkdirs()
                var total = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) {
                                return false
                            }
                            output.write(buf, 0, n)
                        }
                    }
                }
                true
            } catch (_: Exception) {
                false
            } finally {
                conn.disconnect()
            }
        }
    }

    internal val KNOWN_CLI_TO_NODE_PACKAGE: Map<String, String> = mapOf(
        "prettier" to "prettier",
        "eslint" to "eslint",
        "tsc" to "typescript",
        "tsserver" to "typescript",
        "live-server" to "live-server",
        "http-server" to "http-server",
        "pyright" to "pyright",
        "pyright-langserver" to "pyright",
        "yaml-language-server" to "yaml-language-server",
        "bash-language-server" to "bash-language-server",
        "vscode-json-languageserver" to "vscode-json-languageserver",
        "vscode-html-language-server" to "vscode-langservers-extracted",
        "vscode-css-language-server" to "vscode-langservers-extracted"
    )

    internal val KNOWN_CLI_TO_PYTHON_PACKAGE: Map<String, String> = mapOf(
        "black" to "black",
        "isort" to "isort",
        "flake8" to "flake8",
        "pylint" to "pylint",
        "autopep8" to "autopep8",
        "mypy" to "mypy",
        "pylsp" to "python-lsp-server",
        "jedi-language-server" to "jedi-language-server"
    )

    internal val NATIVE_UNSUPPORTED_CLI_GUIDANCE: Map<String, String> = mapOf(
        "ruff" to "ruff ships native Rust executables that cannot be downloaded outside the app binary. Switch formatter/linter to black or flake8.",
        "rust-analyzer" to "rust-analyzer requires an arm64 Linux Rust toolchain binary bundled with the app.",
        "clangd" to "clangd requires a native arm64 LLVM binary.",
        "gopls" to "gopls requires a native arm64 Go toolchain binary."
    )

    private val EXTENSION_TOOL_HINTS: Map<String, List<DepRequirement>> = mapOf(
        "esbenp.prettier-vscode" to listOf(
            DepRequirement(DepKind.NODE_PACKAGE, "prettier", source = "esbenp.prettier-vscode", reason = "Formatter CLI/module")
        ),
        "dbaeumer.vscode-eslint" to listOf(
            DepRequirement(DepKind.NODE_PACKAGE, "eslint", source = "dbaeumer.vscode-eslint", reason = "ESLint engine")
        ),
        "ms-python.black-formatter" to listOf(
            DepRequirement(DepKind.PYTHON_PACKAGE, "black", source = "ms-python.black-formatter", reason = "Python formatter")
        ),
        "ms-python.isort" to listOf(
            DepRequirement(DepKind.PYTHON_PACKAGE, "isort", source = "ms-python.isort", reason = "Python import sorter")
        ),
        "ms-python.flake8" to listOf(
            DepRequirement(DepKind.PYTHON_PACKAGE, "flake8", source = "ms-python.flake8", reason = "Python linter")
        ),
        "ms-python.pylint" to listOf(
            DepRequirement(DepKind.PYTHON_PACKAGE, "pylint", source = "ms-python.pylint", reason = "Python linter")
        ),
        "ms-python.autopep8" to listOf(
            DepRequirement(DepKind.PYTHON_PACKAGE, "autopep8", source = "ms-python.autopep8", reason = "Python formatter")
        ),
        "redhat.vscode-yaml" to listOf(
            DepRequirement(DepKind.NODE_PACKAGE, "yaml-language-server", source = "redhat.vscode-yaml", reason = "YAML language server")
        ),
        "mads-hartmann.bash-ide-vscode" to listOf(
            DepRequirement(DepKind.NODE_PACKAGE, "bash-language-server", source = "mads-hartmann.bash-ide-vscode", reason = "Bash language server")
        ),
        "charliermarsh.ruff" to listOf(
            DepRequirement(DepKind.NATIVE_GUIDANCE, "ruff", source = "charliermarsh.ruff", reason = NATIVE_UNSUPPORTED_CLI_GUIDANCE.getValue("ruff"))
        ),
        "rust-lang.rust-analyzer" to listOf(
            DepRequirement(DepKind.NATIVE_GUIDANCE, "rust-analyzer", source = "rust-lang.rust-analyzer", reason = NATIVE_UNSUPPORTED_CLI_GUIDANCE.getValue("rust-analyzer"))
        )
    )

    private val SAFE_NPM_PKG_REGEX = Regex("^(@[a-z0-9-~][a-z0-9._~-]*/)?[a-z0-9-~][a-z0-9._~-]*$")
    private val SAFE_PY_PKG_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,80}$")

    private val DISALLOWED_BINARY_EXTENSIONS = setOf(
        ".node", ".so", ".dll", ".exe", ".dylib", ".a", ".lib", ".dex", ".jar"
    )

    fun depsRootDir(homeDir: File): File = File(homeDir, ".local/share/vscodium-deps")

    fun nodeModulesDir(homeDir: File): File = File(depsRootDir(homeDir), "node/node_modules")

    fun pythonDepsDir(homeDir: File): File = File(depsRootDir(homeDir), "python")

    fun localBinDir(homeDir: File): File = File(homeDir, ".local/bin")

    fun isValidNpmPackageName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 160) return false
        if (trimmed.contains("..") || trimmed.contains('\\') || trimmed.contains(' ')) return false
        return SAFE_NPM_PKG_REGEX.matches(trimmed)
    }

    fun isValidPythonPackageName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.contains("..")) return false
        return SAFE_PY_PKG_REGEX.matches(trimmed)
    }

    internal fun isDisallowedBinaryFileName(entryPath: String): Boolean {
        val lower = entryPath.lowercase(Locale.ROOT)
        if (DISALLOWED_BINARY_EXTENSIONS.any { lower.endsWith(it) }) return true
        val fileName = lower.substringAfterLast('/')
        if (fileName.contains(".so.")) return true
        return false
    }

    internal fun hasBinaryMagicHeader(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // ELF: 0x7F 'E' 'L' 'F'
        if (b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46) return true
        // Windows PE / DOS MZ
        if (b0 == 0x4D && b1 == 0x5A) return true
        // DEX: "dex\n"
        if (b0 == 0x64 && b1 == 0x65 && b2 == 0x78 && b3 == 0x0A) return true
        // Mach-O 32/64 big/little endian & universal fat binary
        if ((b0 == 0xFE && b1 == 0xED && b2 == 0xFA && (b3 == 0xCE || b3 == 0xCF)) ||
            ((b0 == 0xCE || b0 == 0xCF) && b1 == 0xFA && b2 == 0xED && b3 == 0xFE) ||
            (b0 == 0xCA && b1 == 0xFE && b2 == 0xBA && b3 == 0xBE)
        ) {
            return true
        }
        return false
    }

    internal fun buildPurePythonPipCommand(
        pythonBinary: File,
        pythonTargetDir: File,
        packageSpec: String
    ): List<String> = listOf(
        pythonBinary.absolutePath,
        "-m",
        "pip",
        "install",
        "--only-binary=:none:",
        "--disable-pip-version-check",
        "--no-input",
        "--target",
        pythonTargetDir.absolutePath,
        packageSpec.trim()
    )

    internal fun isNodePackageInstalled(homeDir: File, packageName: String): Boolean {
        if (!isValidNpmPackageName(packageName)) return false
        val parts = packageName.split('/')
        val pkgDir = parts.fold(nodeModulesDir(homeDir)) { acc, seg -> File(acc, seg) }
        return File(pkgDir, "package.json").isFile
    }

    internal fun isPythonPackageInstalled(homeDir: File, packageName: String): Boolean {
        if (!isValidPythonPackageName(packageName)) return false
        val pyDir = pythonDepsDir(homeDir)
        if (!pyDir.isDirectory) return false
        val normalized = packageName.trim().lowercase(Locale.ROOT).replace('-', '_')
        val children = pyDir.listFiles().orEmpty()
        return children.any { child ->
            val name = child.name.lowercase(Locale.ROOT)
            name == normalized ||
                name == "$normalized.py" ||
                (name.startsWith("${normalized}-") && name.endsWith(".dist-info"))
        }
    }

    internal fun scanDependencies(
        extensionsDir: File,
        workspaceDir: File? = null
    ): DependencyPlan {
        val nodeReqs = linkedMapOf<String, DepRequirement>()
        val pythonReqs = linkedMapOf<String, DepRequirement>()
        val nativeReqs = linkedMapOf<String, DepRequirement>()

        fun addReq(req: DepRequirement) {
            if (nodeReqs.size + pythonReqs.size >= MAX_AUTO_DEPS && req.kind != DepKind.NATIVE_GUIDANCE) {
                return
            }
            when (req.kind) {
                DepKind.NODE_PACKAGE -> nodeReqs.putIfAbsent(req.name.lowercase(Locale.ROOT), req)
                DepKind.PYTHON_PACKAGE -> pythonReqs.putIfAbsent(req.name.lowercase(Locale.ROOT), req)
                DepKind.CLI_TOOL -> {
                    val key = req.name.lowercase(Locale.ROOT)
                    KNOWN_CLI_TO_NODE_PACKAGE[key]?.let { pkg ->
                        nodeReqs.putIfAbsent(pkg, req.copy(kind = DepKind.NODE_PACKAGE, name = pkg))
                    } ?: KNOWN_CLI_TO_PYTHON_PACKAGE[key]?.let { pkg ->
                        pythonReqs.putIfAbsent(pkg, req.copy(kind = DepKind.PYTHON_PACKAGE, name = pkg))
                    } ?: NATIVE_UNSUPPORTED_CLI_GUIDANCE[key]?.let { reason ->
                        nativeReqs.putIfAbsent(key, req.copy(kind = DepKind.NATIVE_GUIDANCE, reason = reason))
                    }
                }
                DepKind.NATIVE_GUIDANCE -> nativeReqs.putIfAbsent(req.name.lowercase(Locale.ROOT), req)
            }
        }

        if (extensionsDir.isDirectory) {
            val extDirs = extensionsDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
            for (extDir in extDirs) {
                val pkgFile = File(extDir, "package.json")
                if (!pkgFile.isFile) continue
                try {
                    val pkg = JSONObject(pkgFile.readText(Charsets.UTF_8))
                    val publisher = pkg.optString("publisher", "").trim()
                    val name = pkg.optString("name", "").trim()
                    val extId = if (publisher.isNotEmpty() && name.isNotEmpty()) {
                        "${publisher.lowercase(Locale.ROOT)}.${name.lowercase(Locale.ROOT)}"
                    } else {
                        ExtensionSyncManager.baseIdLower(extDir.name)
                    }
                    EXTENSION_TOOL_HINTS[extId]?.forEach { hint ->
                        if (hint.kind == DepKind.NODE_PACKAGE) {
                            // Skip if the extension already bundles the package locally inside node_modules
                            val bundledPkg = File(extDir, "node_modules/${hint.name}/package.json")
                            if (!bundledPkg.isFile) {
                                addReq(hint)
                            }
                        } else {
                            addReq(hint)
                        }
                    }

                    // Check explicit runtime helper hints declared via extension metadata if present
                    val runtimeDeps = pkg.optJSONObject("vscodiumRuntimeDependencies")
                    if (runtimeDeps != null) {
                        val nodeArr = runtimeDeps.optJSONArray("npm") ?: JSONArray()
                        for (i in 0 until nodeArr.length()) {
                            val pkgName = nodeArr.optString(i, "").trim()
                            if (isValidNpmPackageName(pkgName)) {
                                addReq(DepRequirement(DepKind.NODE_PACKAGE, pkgName, source = extId, reason = "Extension runtime dependency"))
                            }
                        }
                        val pyArr = runtimeDeps.optJSONArray("python") ?: JSONArray()
                        for (i in 0 until pyArr.length()) {
                            val pkgName = pyArr.optString(i, "").trim()
                            if (isValidPythonPackageName(pkgName)) {
                                addReq(DepRequirement(DepKind.PYTHON_PACKAGE, pkgName, source = extId, reason = "Extension runtime dependency"))
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (workspaceDir != null && workspaceDir.isDirectory) {
            if (File(workspaceDir, ".prettierrc").isFile || File(workspaceDir, ".prettierrc.json").isFile) {
                addReq(DepRequirement(DepKind.NODE_PACKAGE, "prettier", source = "workspace", reason = "Prettier config detected"))
            }
            if (File(workspaceDir, ".eslintrc").isFile ||
                File(workspaceDir, ".eslintrc.json").isFile ||
                File(workspaceDir, "eslint.config.js").isFile ||
                File(workspaceDir, "eslint.config.mjs").isFile
            ) {
                addReq(DepRequirement(DepKind.NODE_PACKAGE, "eslint", source = "workspace", reason = "ESLint config detected"))
            }
            if (File(workspaceDir, "tsconfig.json").isFile) {
                addReq(DepRequirement(DepKind.NODE_PACKAGE, "typescript", source = "workspace", reason = "TypeScript config detected"))
            }
        }

        return DependencyPlan(
            nodePackages = nodeReqs.values.toList(),
            pythonPackages = pythonReqs.values.toList(),
            nativeGuidance = nativeReqs.values.toList()
        )
    }

    internal fun installNpmPackage(
        packageName: String,
        homeDir: File,
        tmpDir: File,
        fetcher: HttpFetcher = DefaultHttpFetcher,
        nodePathForWrappers: String? = null
    ): NpmInstallResult {
        val cleanName = packageName.trim()
        if (!isValidNpmPackageName(cleanName)) {
            return NpmInstallResult.Failed(cleanName, "Invalid npm package name")
        }
        if (isNodePackageInstalled(homeDir, cleanName)) {
            return NpmInstallResult.AlreadyPresent(cleanName)
        }

        val encodedPkg = if (cleanName.startsWith("@")) {
            cleanName.replace("/", "%2F")
        } else {
            URLEncoder.encode(cleanName, "UTF-8")
        }
        val metadataRaw = fetcher.getText("$NPM_REGISTRY_BASE/$encodedPkg")
            ?: return NpmInstallResult.Failed(cleanName, "Could not fetch npm metadata for $cleanName")

        val resolvedVersion: String
        val tarballUrl: String
        try {
            val root = JSONObject(metadataRaw)
            val distTags = root.optJSONObject("dist-tags")
            val latest = distTags?.optString("latest", "")?.trim().orEmpty()
            val versions = root.optJSONObject("versions")
            val versionObj = if (latest.isNotEmpty()) versions?.optJSONObject(latest) else null
            val targetObj = versionObj ?: run {
                val keys = versions?.keys()
                var picked: JSONObject? = null
                while (keys != null && keys.hasNext()) {
                    picked = versions.optJSONObject(keys.next())
                }
                picked
            }
            resolvedVersion = targetObj?.optString("version", latest)?.trim().orEmpty().ifEmpty { "latest" }
            tarballUrl = targetObj?.optJSONObject("dist")?.optString("tarball", "")?.trim().orEmpty()
            if (!tarballUrl.startsWith("https://") && !tarballUrl.startsWith("http://127.0.0.1")) {
                return NpmInstallResult.Failed(cleanName, "Missing valid HTTPS tarball URL for $cleanName")
            }
        } catch (e: Exception) {
            return NpmInstallResult.Failed(cleanName, "Invalid npm metadata JSON: ${e.message}")
        }

        tmpDir.mkdirs()
        val safeTmpSlug = cleanName.replace('/', '_').replace('@', '_')
        val tgzFile = File(tmpDir, "npm_${safeTmpSlug}_${System.currentTimeMillis()}.tgz")
        val stageDir = File(tmpDir, "npm_stage_${safeTmpSlug}_${System.currentTimeMillis()}")
        try {
            if (!fetcher.downloadToFile(tarballUrl, tgzFile, MAX_TARBALL_BYTES)) {
                return NpmInstallResult.Failed(cleanName, "Failed downloading tarball for $cleanName")
            }
            stageDir.mkdirs()
            val rejection = unpackAndValidatePureJsTarball(tgzFile, stageDir)
            if (rejection != null) {
                return NpmInstallResult.RejectedNativeBinary(cleanName, rejection.first, rejection.second)
            }

            val pkgJsonFile = File(stageDir, "package.json")
            if (!pkgJsonFile.isFile) {
                return NpmInstallResult.Failed(cleanName, "Downloaded npm package missing package.json")
            }

            val finalTarget = cleanName.split('/').fold(nodeModulesDir(homeDir)) { acc, seg -> File(acc, seg) }
            finalTarget.parentFile?.mkdirs()
            if (finalTarget.exists()) {
                finalTarget.deleteRecursively()
            }
            if (!stageDir.renameTo(finalTarget)) {
                stageDir.copyRecursively(finalTarget, overwrite = true)
                stageDir.deleteRecursively()
            }

            val binCommands = createNodeBinWrappers(cleanName, finalTarget, localBinDir(homeDir), nodePathForWrappers)
            return NpmInstallResult.Installed(cleanName, resolvedVersion, binCommands)
        } catch (e: Exception) {
            return NpmInstallResult.Failed(cleanName, e.message ?: "npm installation failed")
        } finally {
            tgzFile.delete()
            if (stageDir.exists()) stageDir.deleteRecursively()
        }
    }

    /**
     * Extracts `package/...` entries from an npm `.tgz` archive into [destDir],
     * rejecting any native binaries (by extension or ELF/PE/Mach-O/DEX magic bytes)
     * or path traversal attempts. Returns `(entryPath, reason)` if rejected, or `null` on success.
     */
    internal fun unpackAndValidatePureJsTarball(tgzFile: File, destDir: File): Pair<String, String>? {
        val canonicalRoot = destDir.canonicalFile.path
        FileInputStream(tgzFile).use { fis ->
            BufferedInputStream(fis).use { bis ->
                GzipCompressorInputStream(bis).use { gzis ->
                    TarArchiveInputStream(gzis).use { tais ->
                        val headerBuf = ByteArray(16)
                        val copyBuf = ByteArray(16 * 1024)
                        while (true) {
                            val entry = tais.nextEntry ?: break
                            val rawName = entry.name.replace('\\', '/')
                            if (entry.isSymbolicLink || entry.isLink) {
                                return rawName to "Symbolic/hard links are not permitted in npm dependency archives"
                            }
                            val stripped = when {
                                rawName.startsWith("package/") -> rawName.removePrefix("package/")
                                rawName == "package" -> ""
                                else -> rawName
                            }.trimStart('/')
                            if (stripped.isEmpty()) continue
                            if (stripped.split('/').any { it == ".." || it == "." || it.isEmpty() }) {
                                return rawName to "Unsafe archive entry path"
                            }
                            if (isDisallowedBinaryFileName(stripped)) {
                                return stripped to "Disallowed native/binary file extension in npm package"
                            }

                            val outFile = File(destDir, stripped)
                            val outCanonical = outFile.canonicalFile.path
                            if (!outCanonical.startsWith("$canonicalRoot${File.separator}")) {
                                return rawName to "Archive entry escapes destination directory"
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                                continue
                            }
                            outFile.parentFile?.mkdirs()

                            // Inspect leading header bytes before writing remaining content
                            val firstRead = readUpTo(tais, headerBuf)
                            if (firstRead > 0 && hasBinaryMagicHeader(headerBuf, firstRead)) {
                                return stripped to "Executable native binary header detected (ELF/PE/Mach-O/DEX)"
                            }
                            FileOutputStream(outFile).use { out ->
                                if (firstRead > 0) {
                                    out.write(headerBuf, 0, firstRead)
                                }
                                while (true) {
                                    val n = tais.read(copyBuf)
                                    if (n <= 0) break
                                    out.write(copyBuf, 0, n)
                                }
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun readUpTo(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    internal fun createNodeBinWrappers(
        packageName: String,
        installedPkgDir: File,
        binDir: File,
        nodePathForWrappers: String? = null
    ): List<String> {
        val pkgJsonFile = File(installedPkgDir, "package.json")
        if (!pkgJsonFile.isFile) return emptyList()
        val pkg = try {
            JSONObject(pkgJsonFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            return emptyList()
        }
        val binMap = linkedMapOf<String, String>()
        val rawBin = pkg.opt("bin")
        when (rawBin) {
            is String -> {
                val cmdName = packageName.substringAfterLast('/')
                binMap[cmdName] = rawBin
            }
            is JSONObject -> {
                val keys = rawBin.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = rawBin.optString(k, "").trim()
                    if (k.isNotBlank() && v.isNotBlank()) {
                        binMap[k] = v
                    }
                }
            }
        }
        if (binMap.isEmpty()) return emptyList()

        binDir.mkdirs()
        val created = mutableListOf<String>()
        val canonicalPkgRoot = installedPkgDir.canonicalFile.path
        val nodeFallback = nodePathForWrappers?.takeIf { it.isNotBlank() } ?: "node"

        for ((cmd, relPath) in binMap) {
            val cleanCmd = cmd.trim()
            if (!Regex("^[A-Za-z0-9._-]+$").matches(cleanCmd)) continue
            val targetScript = File(installedPkgDir, relPath.trim()).canonicalFile
            if (!targetScript.path.startsWith("$canonicalPkgRoot${File.separator}") || !targetScript.isFile) {
                continue
            }
            val wrapperFile = File(binDir, cleanCmd)
            val escapedPath = targetScript.absolutePath.replace("'", "'\"'\"'")
            val wrapperContent = buildString {
                appendLine("#!/system/bin/sh")
                appendLine("exec \"\${VSCODIUM_SERVER_NODE:-$nodeFallback}\" '$escapedPath' \"\$@\"")
            }
            wrapperFile.writeText(wrapperContent, Charsets.UTF_8)
            wrapperFile.setExecutable(true, false)
            wrapperFile.setReadable(true, false)
            created.add(cleanCmd)
        }
        return created
    }

    internal fun installPythonPackage(
        packageName: String,
        nativeLibDir: String,
        dirs: ServerInstaller.ServerDirs,
        context: Context? = null
    ): MissingDepOutcome {
        val cleanPkg = packageName.trim()
        if (!isValidPythonPackageName(cleanPkg)) {
            return MissingDepOutcome.Failed(cleanPkg, "Invalid Python package name")
        }
        if (isPythonPackageInstalled(dirs.homeDir, cleanPkg)) {
            return MissingDepOutcome.AlreadyPresent(cleanPkg, DepKind.PYTHON_PACKAGE, "Python package '$cleanPkg' is already installed")
        }
        val pythonBinary = File(nativeLibDir, "libt_python3.so")
        if (!pythonBinary.exists()) {
            return MissingDepOutcome.Unsupported(cleanPkg, "Bundled Python runtime (libt_python3.so) is not available")
        }
        pythonBinary.setExecutable(true, false)
        val pyDepsDir = pythonDepsDir(dirs.homeDir).apply { mkdirs() }
        val cmd = buildPurePythonPipCommand(pythonBinary, pyDepsDir, cleanPkg)

        return try {
            val pb = ProcessBuilder(cmd)
            val env = pb.environment()
            env["HOME"] = dirs.homeDir.absolutePath
            env["TMPDIR"] = dirs.tmpDir.absolutePath
            env["PYTHONHOME"] = dirs.toolsDir.absolutePath
            env["VSCODIUM_PYTHONHOME"] = dirs.toolsDir.absolutePath
            env["LD_LIBRARY_PATH"] = "$nativeLibDir:${dirs.serverDir.absolutePath}"
            env["PIP_CACHE_DIR"] = File(dirs.homeDir, ".cache/pip").apply { mkdirs() }.absolutePath
            val caCert = listOf(dirs.toolsCaCertFile, dirs.caCertFile).firstOrNull { it.exists() && it.length() > 0L }
            if (caCert != null) {
                env["SSL_CERT_FILE"] = caCert.absolutePath
                env["PIP_CERT"] = caCert.absolutePath
                env["REQUESTS_CA_BUNDLE"] = caCert.absolutePath
            }
            if (context != null) {
                ServerProcess.refreshRuntimeDnsConfig(context)
            }
            env["RES_OPTIONS"] = "timeout:2 attempts:2 single-request-reopen"

            val proc = pb.redirectErrorStream(true).start()
            val outBuf = ByteArrayOutputStream()
            proc.inputStream.use { it.copyTo(outBuf) }
            val finished = proc.waitFor(45, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return MissingDepOutcome.Failed(cleanPkg, "Timed out installing pure-Python package $cleanPkg")
            }

            // Defense-in-depth: remove any native binary files if an sdist tried to drop them
            pruneDisallowedBinaries(pyDepsDir)

            if (proc.exitValue() == 0) {
                createPythonBinWrapperIfTool(cleanPkg, pythonBinary, dirs)
                MissingDepOutcome.Installed(cleanPkg, DepKind.PYTHON_PACKAGE, "Installed pure-Python package '$cleanPkg'")
            } else {
                val outputTail = outBuf.toString(Charsets.UTF_8.name()).takeLast(240).trim()
                MissingDepOutcome.Failed(cleanPkg, "pip exited with ${proc.exitValue()}: $outputTail")
            }
        } catch (e: Exception) {
            MissingDepOutcome.Failed(cleanPkg, e.message ?: "Failed installing Python package $cleanPkg")
        }
    }

    internal fun pruneDisallowedBinaries(rootDir: File): Int {
        if (!rootDir.isDirectory) return 0
        var removed = 0
        rootDir.walkTopDown().forEach { f ->
            if (f.isFile) {
                val disallowExt = isDisallowedBinaryFileName(f.name)
                val disallowMagic = if (!disallowExt && f.length() >= 4L) {
                    val header = ByteArray(4)
                    val n = try {
                        FileInputStream(f).use { it.read(header) }
                    } catch (_: Exception) {
                        0
                    }
                    n == 4 && hasBinaryMagicHeader(header, 4)
                } else {
                    false
                }
                if (disallowExt || disallowMagic) {
                    if (f.delete()) removed++
                }
            }
        }
        return removed
    }

    private fun createPythonBinWrapperIfTool(
        packageName: String,
        pythonBinary: File,
        dirs: ServerInstaller.ServerDirs
    ) {
        val clean = packageName.lowercase(Locale.ROOT)
        val cliAliases = KNOWN_CLI_TO_PYTHON_PACKAGE.filterValues { it == clean }.keys
        if (cliAliases.isEmpty() && clean !in setOf("black", "isort", "flake8", "pylint", "autopep8", "mypy")) {
            return
        }
        val commands = if (cliAliases.isNotEmpty()) cliAliases else setOf(clean)
        val binDir = localBinDir(dirs.homeDir).apply { mkdirs() }
        val pyDepsDir = pythonDepsDir(dirs.homeDir)
        for (cmd in commands) {
            val moduleRun = when (cmd) {
                "pylsp" -> "pylsp"
                "jedi-language-server" -> "jedi_language_server"
                else -> cmd.replace('-', '_')
            }
            val wrapper = File(binDir, cmd)
            wrapper.writeText(
                buildString {
                    appendLine("#!/system/bin/sh")
                    appendLine("export PYTHONHOME='${dirs.toolsDir.absolutePath.replace("'", "'\"'\"'")}'")
                    appendLine("export PYTHONPATH='${pyDepsDir.absolutePath.replace("'", "'\"'\"'")}'\${PYTHONPATH:+:\$PYTHONPATH}")
                    appendLine("exec '${pythonBinary.absolutePath.replace("'", "'\"'\"'")}' -m $moduleRun \"\$@\"")
                },
                Charsets.UTF_8
            )
            wrapper.setExecutable(true, false)
            wrapper.setReadable(true, false)
        }
    }

    fun reconcileExtensionDependencies(
        context: Context,
        dirs: ServerInstaller.ServerDirs,
        workspaceDir: File? = null,
        fetcher: HttpFetcher = DefaultHttpFetcher,
        onProgress: ((message: String, detail: String) -> Unit)? = null
    ): DependencyInstallSummary {
        val plan = scanDependencies(dirs.extensionsDir, workspaceDir)
        if (plan.isEmpty) return DependencyInstallSummary()

        val installed = mutableListOf<String>()
        val alreadyPresent = mutableListOf<String>()
        val skippedUnsupported = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val guidance = mutableListOf<String>()

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val nodePath = listOf(
            File(nativeLibDir, "libnode.so"),
            File(dirs.serverDir, "node")
        ).firstOrNull { it.exists() }?.absolutePath

        for (req in plan.nodePackages) {
            onProgress?.invoke("Installing extension dependencies", "Checking ${req.name}")
            when (val res = installNpmPackage(req.name, dirs.homeDir, dirs.tmpDir, fetcher, nodePath)) {
                is NpmInstallResult.Installed -> installed.add("node:${res.packageName}@${res.version}")
                is NpmInstallResult.AlreadyPresent -> alreadyPresent.add("node:${res.packageName}")
                is NpmInstallResult.RejectedNativeBinary -> {
                    Log.w(TAG, "Rejected native npm package ${req.name}: ${res.entryPath} (${res.reason})")
                    skippedUnsupported.add("node:${req.name}")
                }
                is NpmInstallResult.Failed -> {
                    Log.w(TAG, "Skipped unavailable dependency ${req.name}: ${res.reason}")
                    failed.add("node:${req.name}")
                }
            }
        }

        for (req in plan.pythonPackages) {
            onProgress?.invoke("Installing extension dependencies", "Checking ${req.name}")
            when (val res = installPythonPackage(req.name, nativeLibDir, dirs, context)) {
                is MissingDepOutcome.Installed -> installed.add("python:${req.name}")
                is MissingDepOutcome.AlreadyPresent -> alreadyPresent.add("python:${req.name}")
                is MissingDepOutcome.Unsupported -> skippedUnsupported.add("python:${req.name}")
                is MissingDepOutcome.Failed -> failed.add("python:${req.name}")
            }
        }

        for (g in plan.nativeGuidance) {
            guidance.add("${g.name}: ${g.reason}")
        }

        return DependencyInstallSummary(
            installed = installed,
            alreadyPresent = alreadyPresent,
            skippedUnsupported = skippedUnsupported,
            failed = failed,
            guidanceMessages = guidance
        )
    }

    fun handleMissingDepRequest(
        context: Context,
        paths: InstanceStore.InstancePaths,
        report: FolderPickerIpc.MissingDepReport,
        fetcher: HttpFetcher = DefaultHttpFetcher
    ): MissingDepOutcome {
        val toolsDir = File(context.filesDir, "tools")
        val shimDir = File(context.filesDir, "shim")
        val dirs = ServerInstaller.ServerDirs(
            serverDir = File(context.filesDir, "server/current"),
            homeDir = paths.homeDir,
            tmpDir = paths.tmpDir,
            userDataDir = paths.userDataDir,
            extensionsDir = paths.extensionsDir,
            serverDataDir = paths.serverDataDir,
            workspaceDir = File(context.filesDir, "workspace"),
            shimFile = File(shimDir, "preload-platform-shim.js"),
            caCertFile = File(shimDir, "cacert.pem"),
            ipcDir = paths.ipcDir,
            toolsDir = toolsDir
        )
        return handleMissingDepRequest(context, dirs, report, fetcher)
    }

    fun handleMissingDepRequest(
        context: Context,
        dirs: ServerInstaller.ServerDirs,
        report: FolderPickerIpc.MissingDepReport,
        fetcher: HttpFetcher = DefaultHttpFetcher
    ): MissingDepOutcome {
        val rawModule = report.module.trim()
        val kindLower = report.kind.trim().lowercase(Locale.ROOT)
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val nodePath = listOf(
            File(nativeLibDir, "libnode.so"),
            File(dirs.serverDir, "node")
        ).firstOrNull { it.exists() }?.absolutePath

        if (kindLower == "cli") {
            val cmdLower = rawModule.lowercase(Locale.ROOT)
            NATIVE_UNSUPPORTED_CLI_GUIDANCE[cmdLower]?.let { reason ->
                return MissingDepOutcome.Unsupported(rawModule, reason)
            }
            KNOWN_CLI_TO_NODE_PACKAGE[cmdLower]?.let { npmPkg ->
                return when (val r = installNpmPackage(npmPkg, dirs.homeDir, dirs.tmpDir, fetcher, nodePath)) {
                    is NpmInstallResult.Installed ->
                        MissingDepOutcome.Installed(npmPkg, DepKind.CLI_TOOL, "Installed CLI dependency '$rawModule' ($npmPkg ${r.version})")
                    is NpmInstallResult.AlreadyPresent ->
                        MissingDepOutcome.AlreadyPresent(npmPkg, DepKind.CLI_TOOL, "CLI dependency '$rawModule' is already installed")
                    is NpmInstallResult.RejectedNativeBinary ->
                        MissingDepOutcome.Unsupported(npmPkg, "Cannot install '$npmPkg' because it contains native binaries (${r.entryPath})")
                    is NpmInstallResult.Failed ->
                        MissingDepOutcome.Failed(npmPkg, r.reason)
                }
            }
            KNOWN_CLI_TO_PYTHON_PACKAGE[cmdLower]?.let { pyPkg ->
                return installPythonPackage(pyPkg, nativeLibDir, dirs, context)
            }
            return MissingDepOutcome.Unsupported(
                rawModule,
                "Command '$rawModule' is not a recognized pure-JS or pure-Python dependency."
            )
        }

        if (kindLower == "python") {
            return installPythonPackage(rawModule, nativeLibDir, dirs, context)
        }

        return when (val r = installNpmPackage(rawModule, dirs.homeDir, dirs.tmpDir, fetcher, nodePath)) {
            is NpmInstallResult.Installed ->
                MissingDepOutcome.Installed(rawModule, DepKind.NODE_PACKAGE, "Installed dependency '$rawModule' (${r.version})")
            is NpmInstallResult.AlreadyPresent ->
                MissingDepOutcome.AlreadyPresent(rawModule, DepKind.NODE_PACKAGE, "Dependency '$rawModule' is already installed")
            is NpmInstallResult.RejectedNativeBinary ->
                MissingDepOutcome.Unsupported(rawModule, "Cannot install '$rawModule' because it contains native binaries (${r.entryPath})")
            is NpmInstallResult.Failed ->
                MissingDepOutcome.Failed(rawModule, r.reason)
        }
    }
}
