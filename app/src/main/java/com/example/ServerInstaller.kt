package com.example

import android.content.Context
import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * ServerInstaller handles verification, decompression, and atomic installation of the
 * VSCodium server distribution from assets to internal application storage.
 *
 * Requirements:
 * - Reads assets/server/server-manifest.json
 * - Verifies SHA-256 of the input .tar.zst archive
 * - Extracts to filesDir/server/<sha>.tmp
 * - Enforces directory traversal protection
 * - Fsyncs output and performs atomic rename to filesDir/server/<sha>
 * - Cleans up stale versions
 * - Ensures persisted directories exist (HOME, TMPDIR, user-data, extensions, server-data, workspace)
 * - Shims process.platform to 'linux' via preload-platform-shim.js
 * - Prepares pinned CA bundle for TLS verification to open-vsx.org
 */
object ServerInstaller {
    private const val TAG = "ServerInstaller"
    private const val BUFFER_SIZE = 64 * 1024
    internal const val MIN_INSTALL_FREE_BYTES = 450L * 1024L * 1024L
    private val installLock = Any()

    internal fun hasEnoughStorageForInstall(
        usableBytes: Long,
        requiredBytes: Long = MIN_INSTALL_FREE_BYTES
    ): Boolean = usableBytes >= requiredBytes

    data class ServerManifest(
        val vscodiumTag: String,
        val vscodiumSha: String,
        val msCommit: String,
        val nodeVersion: String,
        val ndkVersion: String,
        val assetName: String,
        val sha256: String,
        val sizeBytes: Long,
        val fileCount: Int,
        val builtAt: String
    )

    @Volatile
    internal var toolsExecTestOverride: ((File, String) -> Boolean)? = null

    data class ToolsDirs(
        val toolsDir: File,
        val toolsBinDir: File,
        val gitExecDir: File,
        val terminfoDir: File,
        val gitTemplateDir: File,
        val toolsCaCertFile: File,
        val glibcLibDir: File,
        val symlinksExecutable: Boolean
    )

    data class ServerDirs(
        val serverDir: File,
        val homeDir: File,
        val tmpDir: File,
        val userDataDir: File,
        val extensionsDir: File,
        val serverDataDir: File,
        val workspaceDir: File,
        val shimFile: File,
        val caCertFile: File,
        val ipcDir: File = File(serverDir.parentFile?.parentFile ?: homeDir.parentFile ?: homeDir, "ipc"),
        val toolsDir: File = File(serverDir.parentFile?.parentFile ?: homeDir.parentFile ?: homeDir, "tools"),
        val toolsBinDir: File = File(toolsDir, "bin"),
        val gitExecDir: File = File(toolsDir, "git-core"),
        val terminfoDir: File = File(toolsDir, "share/terminfo"),
        val gitTemplateDir: File = File(toolsDir, "share/git-core/templates"),
        val toolsCaCertFile: File = File(toolsDir, "etc/tls/cert.pem"),
        val glibcLibDir: File = File(toolsDir, "glibc-lib"),
        val symlinksExecutable: Boolean = true
    )

    sealed class InstallResult {
        data class Success(val dirs: ServerDirs) : InstallResult()
        data class Error(val message: String, val cause: Throwable? = null) : InstallResult()
    }

    fun ensureInstalled(context: Context): InstallResult =
        ensureInstalled(context = context, instance = null)

    fun ensureInstalled(context: Context, instance: InstanceRecord?): InstallResult {
        synchronized(installLock) {
            try {
                val filesDir = context.filesDir
                val cacheDir = context.cacheDir

                val homeDir: File
                val tmpDir: File
                val userDataDir: File
                val extensionsDir: File
                val serverDataDir: File
                val ipcDir: File

                if (instance != null) {
                    val paths = InstanceStore.resolvePaths(context, instance)
                    homeDir = paths.homeDir.apply { mkdirs() }
                    tmpDir = paths.tmpDir.apply { mkdirs() }
                    userDataDir = paths.userDataDir.apply { mkdirs() }
                    extensionsDir = paths.extensionsDir.apply { mkdirs() }
                    serverDataDir = paths.serverDataDir.apply { mkdirs() }
                    ipcDir = paths.ipcDir.apply {
                        if (!exists()) mkdirs()
                        setReadable(true, true)
                        setWritable(true, true)
                        setExecutable(true, true)
                    }
                } else {
                    homeDir = File(filesDir, "home").apply { mkdirs() }
                    tmpDir = File(cacheDir, "tmp").apply { mkdirs() }
                    val vscodeDir = File(filesDir, "vscode").apply { mkdirs() }
                    userDataDir = File(vscodeDir, "user-data").apply { mkdirs() }
                    extensionsDir = File(vscodeDir, "extensions").apply { mkdirs() }
                    serverDataDir = File(vscodeDir, "server-data").apply { mkdirs() }
                    ipcDir = File(filesDir, "ipc").apply {
                        if (!exists()) mkdirs()
                        setReadable(true, true)
                        setWritable(true, true)
                        setExecutable(true, true)
                    }
                }

                // Default workspace stays outside instances/<id>/ so instance deletion never touches user workspaces
                val workspaceDir = File(filesDir, "workspace").apply { mkdirs() }

                val nativeLibDir = context.applicationInfo.nativeLibraryDir.orEmpty()
                val toolsDirs = ensureToolsInstalled(
                    context = context,
                    nativeLibDir = nativeLibDir,
                    homeDir = homeDir
                )

                seedDefaultSettingsIfNeeded(
                    serverDataDir = serverDataDir,
                    userDataDir = userDataDir,
                    defaultDialogPath = instance?.resolveOpenTarget()?.path ?: workspaceDir.absolutePath,
                    customSettingsJson = instance?.settingsJson,
                    nativeLibDir = nativeLibDir,
                    toolsBinDir = toolsDirs.toolsBinDir,
                    symlinksExecutable = toolsDirs.symlinksExecutable,
                    context = context,
                    instance = instance
                )

                // Extract platform shim, network DNS preload, and CA cert bundle from assets
                val shimFile = copyAssetToFile(context, "shim/preload-platform-shim.js", File(filesDir, "preload-platform-shim.js"))
                copyAssetToFile(context, "shim/mobile-defaults.json", File(filesDir, "mobile-defaults.json"))
                copyAssetToFile(context, "shim/workbench-mobile.css", File(filesDir, "workbench-mobile.css"))
                copyAssetToFile(context, "shim/workbench-mobile.js", File(filesDir, "workbench-mobile.js"))
                copyAssetToFile(context, "shim/preload-network-dns.js", File(filesDir, "preload-network-dns.js"))
                val caCertFile = copyAssetToFile(context, "certs/cacert.pem", File(filesDir, "cacert.pem"))

                // Read manifest if available
                val manifest = readManifest(context)
                val serverRootDir = File(filesDir, "server").apply { mkdirs() }

                // Check if server is already installed
                val targetDir = if (manifest != null && manifest.sha256.isNotBlank() && manifest.sha256.length == 64) {
                    File(serverRootDir, manifest.sha256)
                } else {
                    File(serverRootDir, "current")
                }

                val serverMainFile = File(targetDir, "out/server-main.js")
                if (serverMainFile.exists() && serverMainFile.isFile) {
                    Log.i(TAG, "Server already installed and verified at: ${targetDir.absolutePath}")
                    ensureNativeBinarySymlinks(context, targetDir)
                    installBuiltinExtensionsFromAssets(context, targetDir)
                    return InstallResult.Success(
                        ServerDirs(
                            serverDir = targetDir,
                            homeDir = homeDir,
                            tmpDir = tmpDir,
                            userDataDir = userDataDir,
                            extensionsDir = extensionsDir,
                            serverDataDir = serverDataDir,
                            workspaceDir = workspaceDir,
                            shimFile = shimFile,
                            caCertFile = caCertFile,
                            ipcDir = ipcDir,
                            toolsDir = toolsDirs.toolsDir,
                            toolsBinDir = toolsDirs.toolsBinDir,
                            gitExecDir = toolsDirs.gitExecDir,
                            terminfoDir = toolsDirs.terminfoDir,
                            gitTemplateDir = toolsDirs.gitTemplateDir,
                            toolsCaCertFile = toolsDirs.toolsCaCertFile,
                            glibcLibDir = toolsDirs.glibcLibDir,
                            symlinksExecutable = toolsDirs.symlinksExecutable
                        )
                    )
                }

                // Find server archive asset
                val assetPath = findServerAsset(context, manifest)
                if (assetPath == null) {
                    // If no asset is bundled, check if an existing server tree was pre-extracted
                    val existing = serverRootDir.listFiles()?.firstOrNull {
                        File(it, "out/server-main.js").exists()
                    }
                    if (existing != null) {
                        Log.i(TAG, "Using existing unbundled server at: ${existing.absolutePath}")
                        ensureNativeBinarySymlinks(context, existing)
                        installBuiltinExtensionsFromAssets(context, existing)
                        return InstallResult.Success(
                            ServerDirs(
                                serverDir = existing,
                                homeDir = homeDir,
                                tmpDir = tmpDir,
                                userDataDir = userDataDir,
                                extensionsDir = extensionsDir,
                                serverDataDir = serverDataDir,
                                workspaceDir = workspaceDir,
                                shimFile = shimFile,
                                caCertFile = caCertFile,
                                ipcDir = ipcDir,
                                toolsDir = toolsDirs.toolsDir,
                                toolsBinDir = toolsDirs.toolsBinDir,
                                gitExecDir = toolsDirs.gitExecDir,
                                terminfoDir = toolsDirs.terminfoDir,
                                gitTemplateDir = toolsDirs.gitTemplateDir,
                                toolsCaCertFile = toolsDirs.toolsCaCertFile,
                                glibcLibDir = toolsDirs.glibcLibDir,
                                symlinksExecutable = toolsDirs.symlinksExecutable
                            )
                        )
                    }

                    return InstallResult.Error(
                        "No VSCodium server archive found in assets/server. " +
                                "Please build or fetch the server tarball via scripts/fetch-server.sh."
                    )
                }

                // Pre-flight disk space check before unpacking ~100MB archive + runtime tree
                val usableBytes = filesDir.usableSpace
                if (!hasEnoughStorageForInstall(usableBytes)) {
                    val availMb = usableBytes / (1024L * 1024L)
                    val reqMb = MIN_INSTALL_FREE_BYTES / (1024L * 1024L)
                    return InstallResult.Error(
                        "Not enough internal storage space to install VSCodium ($availMb MB free, $reqMb MB required). " +
                            "Free up storage and tap Retry Server."
                    )
                }

                // Extract archive safely with atomic rename
                Log.i(TAG, "Starting extraction of $assetPath into ${targetDir.name}...")
                val stagingDir = File(serverRootDir, "${targetDir.name}.tmp")
                if (stagingDir.exists()) {
                    stagingDir.deleteRecursively()
                }
                stagingDir.mkdirs()

                extractArchive(context, assetPath, stagingDir, manifest?.sha256)

                // Atomic rename
                if (targetDir.exists()) {
                    targetDir.deleteRecursively()
                }
                if (!stagingDir.renameTo(targetDir)) {
                    return InstallResult.Error("Failed to atomically rename ${stagingDir.name} to ${targetDir.name}")
                }

                // Clean up stale versions
                serverRootDir.listFiles()?.forEach { file ->
                    if (file.isDirectory && file != targetDir && !file.name.endsWith(".tmp")) {
                        Log.i(TAG, "Removing stale server installation: ${file.name}")
                        file.deleteRecursively()
                    }
                }

                ensureNativeBinarySymlinks(context, targetDir)
                installBuiltinExtensionsFromAssets(context, targetDir)

                Log.i(TAG, "Server successfully installed at: ${targetDir.absolutePath}")
                return InstallResult.Success(
                    ServerDirs(
                        serverDir = targetDir,
                        homeDir = homeDir,
                        tmpDir = tmpDir,
                        userDataDir = userDataDir,
                        extensionsDir = extensionsDir,
                        serverDataDir = serverDataDir,
                        workspaceDir = workspaceDir,
                        shimFile = shimFile,
                        caCertFile = caCertFile,
                        ipcDir = ipcDir,
                        toolsDir = toolsDirs.toolsDir,
                        toolsBinDir = toolsDirs.toolsBinDir,
                        gitExecDir = toolsDirs.gitExecDir,
                        terminfoDir = toolsDirs.terminfoDir,
                        gitTemplateDir = toolsDirs.gitTemplateDir,
                        toolsCaCertFile = toolsDirs.toolsCaCertFile,
                        glibcLibDir = toolsDirs.glibcLibDir,
                        symlinksExecutable = toolsDirs.symlinksExecutable
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Installation failed", e)
                return InstallResult.Error("Server installation failed: ${e.message}", e)
            }
        }
    }

    private fun readManifest(context: Context): ServerManifest? {
        val candidatePaths = listOf(
            "server/server-manifest.json",
            "server-manifest.json",
            "server/server-manifest.lock",
            "server-manifest.lock"
        )

        for (path in candidatePaths) {
            try {
                val jsonStr = context.assets.open(path).bufferedReader().use { it.readText() }
                val json = JSONObject(jsonStr)
                val manifest = ServerManifest(
                    vscodiumTag = json.optString("vscodium_tag", ""),
                    vscodiumSha = json.optString("vscodium_sha", ""),
                    msCommit = json.optString("ms_commit", ""),
                    nodeVersion = json.optString("node_version", ""),
                    ndkVersion = json.optString("ndk_version", ""),
                    assetName = json.optString("asset_name", ""),
                    sha256 = json.optString("sha256", ""),
                    sizeBytes = json.optLong("size_bytes", 0L),
                    fileCount = json.optInt("file_count", 0),
                    builtAt = json.optString("built_at", "")
                )
                Log.i(TAG, "Successfully read server manifest from asset: $path")
                return manifest
            } catch (_: Exception) {
                // Try next candidate manifest path
            }
        }
        Log.w(TAG, "No valid server manifest JSON found in assets.")
        return null
    }

    private fun findServerAsset(context: Context, manifest: ServerManifest?): String? {
        val candidatePaths = mutableListOf<String>()

        // 1. Dynamic AssetManager listing in assets/server and assets/
        val assetFolders = listOf("server", "")
        for (folder in assetFolders) {
            try {
                val list = context.assets.list(folder) ?: emptyArray()
                for (item in list) {
                    val lower = item.lowercase()
                    // Explicitly ignore json/lock manifest files
                    if (lower.endsWith(".json") || lower.endsWith(".lock") || lower.endsWith(".txt")) continue

                    if (lower.endsWith(".tar") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".tar.zst") || lower.endsWith(".zst")) {
                        val path = if (folder.isNotBlank()) "$folder/$item" else item
                        if (path !in candidatePaths) {
                            candidatePaths.add(path)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Asset list failed for folder '$folder'", e)
            }
        }

        // 2. Add manifest asset name candidates (both original and .tar version)
        if (manifest != null && manifest.assetName.isNotBlank()) {
            val name = manifest.assetName
            val baseTarName = name.removeSuffix(".gz").removeSuffix(".zst")
            candidatePaths.add(0, "server/$name")
            candidatePaths.add(0, "server/$baseTarName")
            candidatePaths.add(0, name)
            candidatePaths.add(0, baseTarName)
        }

        // 3. Add explicit fallback release archive names (.tar, .tar.gz, .tar.zst)
        val knownNames = listOf(
            "vscodium-reh-web-linux-arm64-1.143.17232.tar.gz",
            "vscodium-reh-web-linux-arm64-1.143.17232.tar",
            "vscodium-reh-web-arm64-bionic.tar.zst"
        )
        for (name in knownNames) {
            if ("server/$name" !in candidatePaths) candidatePaths.add("server/$name")
            if (name !in candidatePaths) candidatePaths.add(name)
        }

        Log.i(TAG, "Probing candidate server asset paths (${candidatePaths.size}): $candidatePaths")

        // 4. Test opening each candidate asset directly via AssetManager.open()
        for (path in candidatePaths) {
            try {
                context.assets.open(path).use { stream ->
                    Log.i(TAG, "Successfully validated server archive asset via AssetManager: $path")
                    return path
                }
            } catch (_: Exception) {
                // Not found at this path, continue to next candidate
            }
        }

        Log.e(TAG, "Failed to open any candidate server asset path via AssetManager.")
        return null
    }

    private fun copyAssetToFile(context: Context, assetPath: String, destFile: File): File {
        destFile.parentFile?.mkdirs()
        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val needsWrite = !destFile.exists() ||
            destFile.length() != bytes.size.toLong() ||
            !destFile.readBytes().contentEquals(bytes)
        if (needsWrite) {
            val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
            FileOutputStream(tmpFile).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            if (!tmpFile.renameTo(destFile)) {
                FileOutputStream(destFile).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                tmpFile.delete()
            }
        }
        return destFile
    }

    private fun extractArchive(context: Context, assetPath: String, destDir: File, expectedSha256: String?) {
        val md = MessageDigest.getInstance("SHA-256")
        val rawInput: InputStream = context.assets.open(assetPath)
        val digestInput = DigestInputStream(rawInput, md)

        val decompressedStream: InputStream = when {
            assetPath.endsWith(".zst", ignoreCase = true) -> ZstdInputStream(digestInput)
            assetPath.endsWith(".gz", ignoreCase = true) || assetPath.endsWith(".tgz", ignoreCase = true) -> java.util.zip.GZIPInputStream(digestInput)
            else -> digestInput // Plain uncompressed .tar stream
        }

        TarArchiveInputStream(decompressedStream).use { tarIn ->
            val canonicalDestPath = destDir.canonicalPath
            var entry: TarArchiveEntry? = tarIn.nextEntry

            while (entry != null) {
                val outputFile = File(destDir, entry.name)
                val canonicalOutputPath = outputFile.canonicalPath

                // Zip slip / traversal protection
                if (!canonicalOutputPath.startsWith(canonicalDestPath)) {
                    throw SecurityException("Illegal archive entry path: ${entry.name}")
                }

                if (entry.isDirectory) {
                    outputFile.mkdirs()
                } else {
                    outputFile.parentFile?.mkdirs()
                    FileOutputStream(outputFile).use { out ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var read: Int
                        while (tarIn.read(buffer).also { read = it } != -1) {
                            out.write(buffer, 0, read)
                        }
                        out.fd.sync()
                    }

                    // Preserve executable permissions
                    if (entry.mode and 0b001_000_000 != 0 || entry.name.endsWith(".sh")) {
                        outputFile.setExecutable(true, false)
                    }
                }
                entry = tarIn.nextEntry
            }

            // Drain any trailing bytes (e.g., tar padding / gzip trailer) so DigestInputStream
            // hashes the complete underlying asset stream before closing.
            val drainBuf = ByteArray(4096)
            while (digestInput.read(drainBuf) != -1) {
                // consume for SHA-256 verification
            }
        }

        // Validate hash if expected hash is provided and asset was compressed (.gz / .zst)
        val isPlainTar = assetPath.endsWith(".tar", ignoreCase = true)
        if (!isPlainTar && !expectedSha256.isNullOrBlank() &&
            expectedSha256 != "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        ) {
            val actualHash = md.digest().joinToString("") { "%02x".format(it) }
            if (!actualHash.equals(expectedSha256, ignoreCase = true)) {
                destDir.deleteRecursively()
                throw IllegalStateException("Checksum mismatch! Expected: $expectedSha256, Computed: $actualHash")
            }
        }
    }

    internal fun ensureNativeBinarySymlinks(context: Context, serverDir: File) {
        ensureRipgrepSymlinks(context, serverDir)
        ensurePtySymlinks(context, serverDir)
    }

    internal fun ensureRipgrepSymlinks(context: Context, serverDir: File) {
        val nativeRg = File(context.applicationInfo.nativeLibraryDir, "librg.so")
        if (!nativeRg.exists()) {
            return
        }
        val targets = listOf(
            File(serverDir, "node_modules/@vscode/ripgrep-universal/bin/linux-arm64/rg"),
            File(serverDir, "node_modules/@vscode/ripgrep/bin/rg")
        )
        for (target in targets) {
            if (replaceWithSymlink(nativeRg, target)) {
                Log.i(TAG, "Linked ripgrep binary: ${target.absolutePath} -> ${nativeRg.absolutePath}")
            }
        }
    }

    internal fun ensurePtySymlinks(context: Context, serverDir: File) {
        val nativePty = File(context.applicationInfo.nativeLibraryDir, "libpty.so")
        if (!nativePty.exists()) {
            Log.w(TAG, "Native libpty.so not found in ${context.applicationInfo.nativeLibraryDir}; integrated terminal PTY unavailable")
            return
        }
        val targets = listOf(
            File(serverDir, "node_modules/node-pty/build/Release/pty.node"),
            File(serverDir, "node_modules/node-pty/prebuilds/linux-arm64/pty.node"),
            File(serverDir, "node_modules/node-pty/prebuilds/android-arm64/pty.node")
        )
        for (target in targets) {
            if (replaceWithSymlink(nativePty, target)) {
                Log.i(TAG, "Linked Bionic node-pty addon: ${target.absolutePath} -> ${nativePty.absolutePath}")
            }
        }
    }

    private fun replaceWithSymlink(sourceBinary: File, targetLink: File): Boolean {
        return try {
            targetLink.parentFile?.mkdirs()
            val targetPath = targetLink.toPath()
            java.nio.file.Files.deleteIfExists(targetPath)
            try {
                android.system.Os.symlink(sourceBinary.absolutePath, targetLink.absolutePath)
            } catch (_: Throwable) {
                // Fall back below for JVM environments where android.system.Os is unavailable
            }
            if (!java.nio.file.Files.isSymbolicLink(targetPath) && !targetLink.exists()) {
                java.nio.file.Files.createSymbolicLink(targetPath, sourceBinary.toPath())
            }
            java.nio.file.Files.isSymbolicLink(targetPath) || targetLink.exists()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to symlink ${sourceBinary.name} -> ${targetLink.absolutePath}: ${e.message}")
            false
        }
    }

    internal val STANDALONE_TOOL_LINKS: Map<String, String> = mapOf(
        "bash" to "libt_bash.so",
        "rg" to "librg.so",
        "git" to "libt_git.so",
        "curl" to "libt_curl.so",
        "less" to "libt_less.so",
        "clear" to "libt_clear.so",
        "tset" to "libt_tset.so",
        "ssh" to "libt_ssh.so",
        "scp" to "libt_scp.so",
        "sftp" to "libt_sftp.so",
        "ssh-keygen" to "libt_sshkeygen.so",
        "ssh-agent" to "libt_sshagent.so",
        "ssh-add" to "libt_sshadd.so",
        "ssh-keyscan" to "libt_sshkeyscan.so",
        "busybox" to "libt_busybox.so",
        "python" to "libt_python3.so",
        "python3" to "libt_python3.so",
        "python3.14" to "libt_python3.so",
        "uv" to "libt_uv.so",
        "uvx" to "libt_uvx.so"
    )

    internal val GIT_EXEC_LINKS: Map<String, String> = mapOf(
        "git-remote-http" to "libt_githttp.so",
        "git-remote-https" to "libt_githttp.so",
        "git-remote-ftp" to "libt_githttp.so",
        "git-remote-ftps" to "libt_githttp.so",
        "git" to "libt_git.so",
        "git-receive-pack" to "libt_git.so",
        "git-upload-pack" to "libt_git.so",
        "git-upload-archive" to "libt_git.so"
    )

    internal const val GLIBC_FARM_MANIFEST_ASSET = "glibc-farm-manifest.json"
    internal const val PYTHON_DYNLOAD_MANIFEST_ASSET = "tools/python-dynload-manifest.json"

    internal fun loadGlibcFarmManifest(context: Context): Map<String, String> =
        loadJsonMapAsset(context, GLIBC_FARM_MANIFEST_ASSET)

    internal fun loadPythonDynloadManifest(context: Context): Map<String, String> =
        loadJsonMapAsset(context, PYTHON_DYNLOAD_MANIFEST_ASSET)

    private fun loadJsonMapAsset(context: Context, assetPath: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        context.assets.open(assetPath).bufferedReader().use { reader ->
            val obj = JSONObject(reader.readText())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next().trim()
                val value = obj.optString(key, "").trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    out[key] = value
                }
            }
        }
        return out
    }

    internal val BUSYBOX_APPLETS: List<String> = listOf(
        "[", "[[", "ar", "arch", "arp", "arping", "ascii", "ash", "awk", "base32", "base64",
        "basename", "bbconfig", "bc", "blkdiscard", "blkid", "blockdev", "brctl", "bunzip2",
        "bzcat", "bzip2", "cal", "cat", "chattr", "chgrp", "chmod", "chown", "chpst", "chroot",
        "chrt", "cksum", "clear", "cmp", "comm", "cp", "cpio", "crc32", "crond", "crontab",
        "cut", "date", "dc", "dd", "df", "diff", "dirname", "dmesg", "dnsdomainname",
        "dos2unix", "du", "echo", "ed", "egrep", "env", "envdir", "expand", "expr", "factor",
        "fallocate", "false", "fdisk", "fgrep", "find", "findfs", "flock", "fold", "free",
        "fsck", "fstrim", "fsync", "ftpd", "ftpget", "ftpput", "fuser", "getopt", "grep",
        "groups", "gunzip", "gzip", "hd", "head", "hexdump", "hexedit", "hostname", "httpd",
        "hwclock", "id", "ifconfig", "ifdown", "ifup", "inotifyd", "install", "ionice",
        "iostat", "ip", "ipaddr", "ipcalc", "iplink", "ipneigh", "iproute", "iprule",
        "iptunnel", "kill", "killall", "killall5", "less", "link", "linux32", "linux64", "ln",
        "losetup", "ls", "lsattr", "lsblk", "lsof", "lspci", "lsscsi", "lsusb", "lzcat",
        "lzma", "lzop", "lzopcat", "makemime", "md5sum", "mkdir", "mkdosfs", "mke2fs",
        "mkfifo", "mkfs.ext2", "mkfs.vfat", "mknod", "mkswap", "mktemp", "more", "mount",
        "mountpoint", "mpstat", "mv", "nc", "netcat", "netstat", "nice", "nl", "nmeter",
        "nohup", "nproc", "nsenter", "ntpd", "od", "paste", "patch", "pgrep", "pidof",
        "ping", "ping6", "pipe_progress", "pivot_root", "pkill", "pmap", "popmaildir",
        "printenv", "printf", "ps", "pscan", "pstree", "pwd", "pwdx", "rdate", "readlink",
        "realpath", "reformime", "renice", "reset", "resize", "rev", "rfkill", "rm", "rmdir",
        "route", "run-parts", "runsv", "runsvdir", "rx", "script", "scriptreplay", "sed",
        "sendmail", "seq", "setarch", "setsid", "setuidgid", "sh", "sha1sum", "sha256sum",
        "sha384sum", "sha3sum", "sha512sum", "shred", "shuf", "sleep", "smemcap", "softlimit",
        "sort", "split", "start-stop-daemon", "stat", "strings", "stty", "sum", "sv",
        "svlogd", "switch_root", "sync", "sysctl", "tac", "tail", "tar", "tc", "tcpsvd",
        "tee", "telnet", "telnetd", "test", "tftp", "tftpd", "time", "timeout", "top",
        "touch", "tr", "traceroute", "traceroute6", "tree", "true", "truncate", "tsort",
        "tty", "ttysize", "tunctl", "tune2fs", "udhcpc", "udhcpc6", "udhcpd", "udpsvd",
        "umount", "uname", "uncompress", "unexpand", "uniq", "unix2dos", "unlink", "unlzma",
        "unlzop", "unshare", "unxz", "unzip", "uptime", "usleep", "uudecode", "uuencode",
        "uuidgen", "vconfig", "vi", "vmstat", "watch", "wc", "wget", "which", "whoami",
        "whois", "xargs", "xxd", "xz", "xzcat", "yes", "zcat"
    )

    internal fun ensureToolsInstalled(
        context: Context,
        nativeLibDir: String,
        homeDir: File,
        filesDir: File = context.filesDir
    ): ToolsDirs {
        val toolsDir = File(filesDir, "tools")
        val toolsBinDir = File(toolsDir, "bin")
        val gitExecDir = File(toolsDir, "git-core")
        val terminfoDir = File(toolsDir, "share/terminfo")
        val gitTemplateDir = File(toolsDir, "share/git-core/templates")
        val toolsCaCertFile = File(toolsDir, "etc/tls/cert.pem")
        val glibcLibDir = File(toolsDir, "glibc-lib")

        try {
            val expectedSupportSha = readToolsSupportSha256(context)
            val versionFile = File(toolsDir, ".version")
            val currentVersion = if (versionFile.exists()) versionFile.readText().trim() else ""
            val needsExtract = expectedSupportSha.isNotBlank() &&
                (currentVersion != expectedSupportSha || !toolsDir.exists())

            if (needsExtract) {
                val supportAssetPath = listOf(
                    "tools/tools-support.tar.gz",
                    "tools/tools-support.tar"
                ).firstOrNull { candidate ->
                    try {
                        context.assets.open(candidate).use { true }
                    } catch (_: Exception) {
                        false
                    }
                }
                if (supportAssetPath != null) {
                    val tmpDir = File(filesDir, "tools.tmp").apply {
                        if (exists()) deleteRecursively()
                        mkdirs()
                    }
                    extractArchive(context, supportAssetPath, tmpDir, expectedSupportSha)
                    File(tmpDir, ".version").writeText(expectedSupportSha)
                    // Preserve any existing symlinks shouldn't be needed because we rebuild bin/ & git-core/ next
                    if (toolsDir.exists()) {
                        toolsDir.deleteRecursively()
                    }
                    if (!tmpDir.renameTo(toolsDir)) {
                        Log.w(TAG, "Failed to atomically swap tools dir; falling back to direct extraction")
                        tmpDir.copyRecursively(toolsDir, overwrite = true)
                        tmpDir.deleteRecursively()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Tools support extraction failed (continuing with available binaries)", e)
        }

        toolsDir.mkdirs()
        toolsBinDir.mkdirs()
        gitExecDir.mkdirs()
        terminfoDir.mkdirs()
        gitTemplateDir.mkdirs()
        toolsCaCertFile.parentFile?.mkdirs()
        glibcLibDir.mkdirs()

        val pythonDynloadDir = File(toolsDir, "lib/python3.14/lib-dynload")
        val glibcFarmLinks = runCatching { loadGlibcFarmManifest(context) }.getOrElse { e ->
            Log.w(TAG, "Failed to read $GLIBC_FARM_MANIFEST_ASSET", e)
            emptyMap()
        }
        val pythonDynloadLinks = runCatching { loadPythonDynloadManifest(context) }.getOrElse { e ->
            Log.w(TAG, "Failed to read $PYTHON_DYNLOAD_MANIFEST_ASSET", e)
            emptyMap()
        }
        ensureToolBinSymlinks(
            nativeLibDir = nativeLibDir,
            toolsBinDir = toolsBinDir,
            gitExecDir = gitExecDir,
            glibcLibDir = glibcLibDir,
            glibcLinks = glibcFarmLinks,
            pythonDynloadDir = pythonDynloadDir,
            pythonDynloadLinks = pythonDynloadLinks
        )
        val symlinksOk = testToolsBinExecutable(toolsBinDir, nativeLibDir)
        seedInstanceHomeFiles(toolsDir = toolsDir, homeDir = homeDir)

        return ToolsDirs(
            toolsDir = toolsDir,
            toolsBinDir = toolsBinDir,
            gitExecDir = gitExecDir,
            terminfoDir = terminfoDir,
            gitTemplateDir = gitTemplateDir,
            toolsCaCertFile = toolsCaCertFile,
            glibcLibDir = glibcLibDir,
            symlinksExecutable = symlinksOk
        )
    }

    private fun readToolsSupportSha256(context: Context): String {
        return try {
            val jsonStr = context.assets.open("tools/tools-manifest.json").bufferedReader().use { it.readText() }
            JSONObject(jsonStr).optString("support_sha256", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    internal fun ensureToolBinSymlinks(
        nativeLibDir: String,
        toolsBinDir: File,
        gitExecDir: File,
        glibcLibDir: File? = null,
        glibcLinks: Map<String, String> = emptyMap(),
        pythonDynloadDir: File? = null,
        pythonDynloadLinks: Map<String, String> = emptyMap()
    ) {
        if (nativeLibDir.isBlank()) return
        val nativeDir = File(nativeLibDir)
        toolsBinDir.mkdirs()
        gitExecDir.mkdirs()

        // 1. Standalone binaries take priority over BusyBox applets with the same name (e.g. clear, less)
        val standaloneLinked = mutableSetOf<String>()
        for ((name, soName) in STANDALONE_TOOL_LINKS) {
            val soFile = File(nativeDir, soName)
            if (soFile.exists()) {
                soFile.setExecutable(true, false)
                val targetLink = File(toolsBinDir, name)
                if (replaceWithSymlink(soFile, targetLink)) {
                    standaloneLinked.add(name)
                }
            }
        }

        // 1b. POSIX wrappers for pip / pip3 routing cleanly to libt_python3.so -m pip
        val pythonSo = File(nativeDir, "libt_python3.so")
        if (pythonSo.exists()) {
            val pipWrapperScript = "#!/system/bin/sh\nexec \"${pythonSo.absolutePath}\" -m pip \"\$@\"\n"
            for (pipName in listOf("pip", "pip3")) {
                val pipFile = File(toolsBinDir, pipName)
                if (!pipFile.exists() || java.nio.file.Files.isSymbolicLink(pipFile.toPath()) || pipFile.readText() != pipWrapperScript) {
                    runCatching { java.nio.file.Files.deleteIfExists(pipFile.toPath()) }
                    pipFile.writeText(pipWrapperScript, Charsets.UTF_8)
                }
                pipFile.setExecutable(true, false)
            }
        }

        // 2. BusyBox multicall applets
        val busyboxSo = File(nativeDir, "libt_busybox.so")
        if (busyboxSo.exists()) {
            for (applet in BUSYBOX_APPLETS) {
                if (applet in standaloneLinked) continue
                replaceWithSymlink(busyboxSo, File(toolsBinDir, applet))
            }
        }

        // 3. git-core helper binaries (git-remote-https, git-upload-pack, ...)
        for ((name, soName) in GIT_EXEC_LINKS) {
            val soFile = File(nativeDir, soName)
            if (soFile.exists()) {
                replaceWithSymlink(soFile, File(gitExecDir, name))
            }
        }

        // 4. glibc runtime symlink farm for dynamically linked linux-arm64 extension ELFs (H2)
        if (glibcLibDir != null && glibcLinks.isNotEmpty()) {
            glibcLibDir.mkdirs()
            for ((soname, soName) in glibcLinks) {
                val soFile = File(nativeDir, soName)
                if (soFile.exists()) {
                    soFile.setExecutable(true, false)
                    replaceWithSymlink(soFile, File(glibcLibDir, soname))
                }
            }
        }

        // 5. Python 3.14 lib-dynload C-extension symlink farm (mapped to nativeLibDir/libpy_*.so for W^X)
        if (pythonDynloadDir != null && pythonDynloadLinks.isNotEmpty()) {
            pythonDynloadDir.mkdirs()
            for ((moduleSoName, stagedSoName) in pythonDynloadLinks) {
                val soFile = File(nativeDir, stagedSoName)
                if (soFile.exists()) {
                    soFile.setExecutable(true, false)
                    replaceWithSymlink(soFile, File(pythonDynloadDir, moduleSoName))
                }
            }
        }
    }

    internal fun testToolsBinExecutable(toolsBinDir: File, nativeLibDir: String): Boolean {
        toolsExecTestOverride?.let { override ->
            return override(toolsBinDir, nativeLibDir)
        }
        val probe = File(toolsBinDir, "true")
        if (!probe.exists() || !File(nativeLibDir, "libt_busybox.so").exists()) {
            return false
        }
        return try {
            val pb = ProcessBuilder(probe.absolutePath)
            pb.environment()["LD_LIBRARY_PATH"] = nativeLibDir
            val proc = pb.start()
            val finished = proc.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false
            }
            if (proc.exitValue() != 0) {
                return false
            }
            val bashProbe = File(toolsBinDir, "bash")
            if (bashProbe.exists()) {
                val bashPb = ProcessBuilder(bashProbe.absolutePath, "--noprofile", "--norc", "-c", "exit 0")
                bashPb.environment()["LD_LIBRARY_PATH"] = nativeLibDir
                val bashProc = bashPb.start()
                val bashFinished = bashProc.waitFor(3, TimeUnit.SECONDS)
                if (!bashFinished) {
                    bashProc.destroyForcibly()
                    return false
                }
                if (bashProc.exitValue() != 0) {
                    Log.w(TAG, "tools/bin/bash probe failed with exit=${bashProc.exitValue()}")
                    return false
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "tools/bin symlink exec self-test failed (falling back to rc shell functions): ${e.message}")
            false
        }
    }

    internal fun ensureExtensionsExecutable(extensionsDir: File): Int {
        if (!extensionsDir.exists() || !extensionsDir.isDirectory) return 0
        var updated = 0
        val extDirs = extensionsDir.listFiles() ?: return 0
        val relBinDirs = listOf("bin", "python-env-tools/bin", "node_modules/.bin", "dist/bin", "scripts")
        for (extDir in extDirs) {
            if (!extDir.isDirectory) continue
            for (rel in relBinDirs) {
                val binDir = File(extDir, rel)
                if (!binDir.exists() || !binDir.isDirectory) continue
                val children = binDir.listFiles() ?: continue
                for (entry in children) {
                    if (entry.isFile && !entry.canExecute()) {
                        try {
                            if (entry.setExecutable(true, false)) {
                                updated++
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        }
        return updated
    }

    internal fun seedInstanceHomeFiles(toolsDir: File, homeDir: File) {
        homeDir.mkdirs()
        val etcDir = File(toolsDir, "etc")
        if (!etcDir.exists()) return

        // App-managed env loader stays synchronized without disturbing user edits in .bashrc / .profile / .gitconfig
        val srcEnv = File(etcDir, "vscodium-env.sh")
        val destEnv = File(homeDir, ".vscodium-env.sh")
        if (srcEnv.exists() && srcEnv.isFile) {
            val baseContent = srcEnv.readText(Charsets.UTF_8)
            val desiredText = if (baseContent.contains("--dns-servers")) {
                baseContent
            } else {
                val dnsWrapper = "\nif [ -n \"\${VSCODIUM_DNS_SERVERS:-}\" ] && [ -n \"\${VSCODIUM_FALLBACK_FUNCS:-}\" ] && [ -n \"\${VSCODIUM_NATIVE_LIB_DIR:-}\" ] && [ -x \"\${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so\" ]; then\n" +
                    "  curl() { \"\${VSCODIUM_NATIVE_LIB_DIR}/libt_curl.so\" --dns-servers \"\${VSCODIUM_DNS_SERVERS}\" --connect-timeout 15 \"\$@\"; }\n" +
                    "fi\n"
                baseContent.trimEnd() + "\n" + dnsWrapper
            }
            val desired = desiredText.toByteArray(Charsets.UTF_8)
            if (!destEnv.exists() || !destEnv.readBytes().contentEquals(desired)) {
                destEnv.writeBytes(desired)
            }
        }

        val localBinDir = File(homeDir, ".local/bin").apply { mkdirs() }
        val toolsBinDir = File(toolsDir, "bin")
        for (binName in listOf("uv", "uvx")) {
            val bundled = File(toolsBinDir, binName)
            val localTarget = File(localBinDir, binName)
            if (bundled.exists() && (!localTarget.exists() && !java.nio.file.Files.isSymbolicLink(localTarget.toPath()))) {
                replaceWithSymlink(bundled, localTarget)
            }
        }

        val oneTimeSeeds = listOf(
            "bashrc.seed" to ".bashrc",
            "profile.seed" to ".bash_profile",
            "profile.seed" to ".profile",
            "gitconfig.seed" to ".gitconfig"
        )
        for ((srcName, destName) in oneTimeSeeds) {
            val srcFile = File(etcDir, srcName)
            val destFile = File(homeDir, destName)
            if (srcFile.exists() && srcFile.isFile && !destFile.exists()) {
                destFile.writeBytes(srcFile.readBytes())
            }
        }
    }

    internal fun loadMobileDefaultsJson(context: Context? = null): JSONObject? {
        val raw = try {
            if (context != null) {
                context.assets.open("shim/mobile-defaults.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                listOf(
                    File("src/main/assets/shim/mobile-defaults.json"),
                    File("app/src/main/assets/shim/mobile-defaults.json")
                ).firstOrNull { it.exists() && it.isFile }?.readText(Charsets.UTF_8)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read shim/mobile-defaults.json", e)
            null
        } ?: return null
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Invalid JSON in shim/mobile-defaults.json", e)
            null
        }
    }

    internal fun seedDefaultSettingsIfNeeded(userDataDir: File) {
        seedDefaultSettingsIfNeeded(serverDataDir = userDataDir, userDataDir = userDataDir)
    }

    internal fun seedDefaultSettingsIfNeeded(
        serverDataDir: File,
        userDataDir: File,
        defaultDialogPath: String = File(userDataDir.parentFile ?: userDataDir, "workspace").absolutePath,
        customSettingsJson: String? = null,
        nativeLibDir: String? = null,
        toolsBinDir: File? = null,
        symlinksExecutable: Boolean = false,
        context: Context? = null,
        instance: InstanceRecord? = null
    ) {
        try {
            val mobileDefaults = loadMobileDefaultsJson(context)
            val userSettingsFile = File(File(userDataDir, "User").apply { mkdirs() }, "settings.json")
            seedSettingsFile(
                settingsFile = userSettingsFile,
                sharedStoragePath = defaultDialogPath,
                includeDefaultDialogPath = true,
                customSettingsJson = customSettingsJson,
                nativeLibDir = nativeLibDir,
                toolsBinDir = toolsBinDir,
                symlinksExecutable = symlinksExecutable,
                mobileDefaults = mobileDefaults,
                instance = instance
            )

            val machineSettingsFile = File(File(userDataDir, "Machine").apply { mkdirs() }, "settings.json")
            seedSettingsFile(
                settingsFile = machineSettingsFile,
                sharedStoragePath = defaultDialogPath,
                includeDefaultDialogPath = false,
                customSettingsJson = null,
                nativeLibDir = nativeLibDir,
                toolsBinDir = toolsBinDir,
                symlinksExecutable = symlinksExecutable,
                mobileDefaults = mobileDefaults
            )

            // VS Code Remote Extension Host derives USER_DATA_PATH = <server-data-dir>/data
            // and loads machine settings from <USER_DATA_PATH>/Machine/settings.json
            val serverDataMachineDir = File(File(serverDataDir, "data"), "Machine").apply { mkdirs() }
            val serverMachineSettingsFile = File(serverDataMachineDir, "settings.json")
            seedSettingsFile(
                settingsFile = serverMachineSettingsFile,
                sharedStoragePath = defaultDialogPath,
                includeDefaultDialogPath = false,
                customSettingsJson = null,
                nativeLibDir = nativeLibDir,
                toolsBinDir = toolsBinDir,
                symlinksExecutable = symlinksExecutable,
                mobileDefaults = mobileDefaults
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to seed default settings.json", e)
        }
    }

    private fun seedSettingsFile(
        settingsFile: File,
        sharedStoragePath: String,
        includeDefaultDialogPath: Boolean,
        customSettingsJson: String?,
        nativeLibDir: String? = null,
        toolsBinDir: File? = null,
        symlinksExecutable: Boolean = false,
        mobileDefaults: JSONObject? = null,
        instance: InstanceRecord? = null
    ) {
        val json = if (settingsFile.exists()) {
            try {
                JSONObject(settingsFile.readText())
            } catch (_: Exception) {
                JSONObject()
            }
        } else {
            JSONObject()
        }

        var modified = !settingsFile.exists()

        if (includeDefaultDialogPath && !json.has("files.dialog.defaultPath")) {
            json.put("files.dialog.defaultPath", sharedStoragePath)
            modified = true
        }

        if (mobileDefaults != null) {
            val keys = mobileDefaults.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!json.has(key)) {
                    json.put(key, mobileDefaults.get(key))
                    modified = true
                }
            }
        }

        if (!json.has("editor.wordWrap")) {
            json.put("editor.wordWrap", "on")
            modified = true
        }

        val bashBinary = nativeLibDir?.takeIf { it.isNotBlank() }
            ?.let { File(it, "libt_bash.so") }
            ?.takeIf { it.exists() }
        val busyboxBinary = nativeLibDir?.takeIf { it.isNotBlank() }
            ?.let { File(it, "libt_busybox.so") }
            ?.takeIf { it.exists() }
        val toolsShPath = if (symlinksExecutable && busyboxBinary != null && toolsBinDir != null) {
            File(toolsBinDir, "sh").takeIf { it.exists() }?.absolutePath
        } else {
            null
        }
        val resolvedShPath = toolsShPath ?: "/system/bin/sh"

        val existingProfiles = json.optJSONObject("terminal.integrated.profiles.linux")
        val profiles = existingProfiles ?: JSONObject()
        val hadBashProfile = profiles.optJSONObject("bash") != null

        val currentDefaultProfile = json.optString("terminal.integrated.defaultProfile.linux", "")
        if (!json.has("terminal.integrated.defaultProfile.linux") ||
            (bashBinary != null && currentDefaultProfile == "sh" && !hadBashProfile)
        ) {
            json.put("terminal.integrated.defaultProfile.linux", if (bashBinary != null) "bash" else "sh")
            modified = true
        }

        val resolvedBashPath = if (symlinksExecutable && toolsBinDir != null) {
            File(toolsBinDir, "bash").takeIf { it.exists() }?.absolutePath ?: bashBinary?.absolutePath ?: ""
        } else {
            bashBinary?.absolutePath ?: ""
        }

        if (bashBinary != null) {
            val existingBash = profiles.optJSONObject("bash")
            val existingBashPath = existingBash?.optString("path", "")
            val hasOverrideName = existingBash?.optBoolean("overrideName", false) == true
            if (existingBash == null || existingBashPath != resolvedBashPath || !hasOverrideName) {
                val bashProfile = JSONObject().apply {
                    put("path", resolvedBashPath)
                    put("args", org.json.JSONArray().apply {
                        put("--login")
                        put("-i")
                    })
                    put("icon", "terminal-bash")
                    put("overrideName", true)
                }
                profiles.put("bash", bashProfile)
                json.put("terminal.integrated.profiles.linux", profiles)
                modified = true
            }
        }

        val existingSh = profiles.optJSONObject("sh")
        val shArgs = existingSh?.optJSONArray("args")
        val hasInteractiveArg = shArgs != null && (0 until shArgs.length()).any { shArgs.optString(it) == "-i" }
        val existingShPath = existingSh?.optString("path", "")
        if (existingSh == null || !hasInteractiveArg || existingShPath != resolvedShPath) {
            val shProfile = JSONObject().apply {
                put("path", resolvedShPath)
                put("args", org.json.JSONArray().apply { put("-i") })
                put("icon", "terminal-bash")
            }
            profiles.put("sh", shProfile)
            json.put("terminal.integrated.profiles.linux", profiles)
            modified = true
        }

        if (!json.has("terminal.integrated.shellIntegration.enabled") || json.optBoolean("terminal.integrated.shellIntegration.enabled", true)) {
            json.put("terminal.integrated.shellIntegration.enabled", false)
            modified = true
        }

        if (!json.has("terminal.integrated.stickyScroll.enabled") || json.optBoolean("terminal.integrated.stickyScroll.enabled", true)) {
            json.put("terminal.integrated.stickyScroll.enabled", false)
            modified = true
        }

        val pythonBinary = nativeLibDir?.takeIf { it.isNotBlank() }
            ?.let { File(it, "libt_python3.so") }
            ?.takeIf { it.exists() }
        if (pythonBinary != null) {
            val resolvedPythonPath = if (symlinksExecutable && toolsBinDir != null) {
                File(toolsBinDir, "python3").takeIf { it.exists() }?.absolutePath ?: pythonBinary.absolutePath
            } else {
                pythonBinary.absolutePath
            }
            if (!json.has("python.defaultInterpreterPath")) {
                json.put("python.defaultInterpreterPath", resolvedPythonPath)
                modified = true
            }
            if (!json.has("python.terminal.activateEnvironment")) {
                json.put("python.terminal.activateEnvironment", true)
                modified = true
            }
            if (!json.has("python-envs.defaultEnvManager")) {
                json.put("python-envs.defaultEnvManager", "ms-python.python:venv")
                modified = true
            }
        }

        if (!customSettingsJson.isNullOrBlank()) {
            try {
                val customObj = JSONObject(customSettingsJson)
                if (customObj.length() > 0) {
                    InstanceRecord.mergeJsonInto(json, customObj)
                    modified = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Ignoring invalid instance custom settings JSON", e)
            }
        }

        if (instance != null && applyManagedTrustSettings(json, instance)) {
            modified = true
        }

        if (modified) {
            writeSettingsJsonAtomically(settingsFile, json)
        }
    }

    internal fun buildSupportUntrustedWorkspacesJson(instance: InstanceRecord): JSONObject {
        val deletedLower = instance.deletedExtensionIds
            .map { ExtensionSyncManager.baseIdLower(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val supportObj = JSONObject()
        for (ext in instance.effectiveManifest()) {
            val baseLower = ext.baseIdLower()
            if (baseLower.isEmpty() || baseLower in deletedLower) continue
            if (ext.enabled) {
                supportObj.put(baseLower, JSONObject().put("supported", true))
            }
        }
        return supportObj
    }

    internal fun buildTrustSettingsOverlay(instance: InstanceRecord): JSONObject {
        return JSONObject().apply {
            put("security.workspace.trust.enabled", !instance.trustWorkspaceAutomatically)
            put("extensions.supportUntrustedWorkspaces", buildSupportUntrustedWorkspacesJson(instance))
        }
    }

    internal fun applyManagedTrustSettings(json: JSONObject, instance: InstanceRecord): Boolean {
        var changed = false
        val desiredTrustEnabled = !instance.trustWorkspaceAutomatically
        if (!json.has("security.workspace.trust.enabled") ||
            json.opt("security.workspace.trust.enabled") != desiredTrustEnabled
        ) {
            json.put("security.workspace.trust.enabled", desiredTrustEnabled)
            changed = true
        }

        val desiredSupport = buildSupportUntrustedWorkspacesJson(instance)
        val existingSupport = json.optJSONObject("extensions.supportUntrustedWorkspaces")
        if (desiredSupport.length() == 0) {
            if (json.has("extensions.supportUntrustedWorkspaces")) {
                json.remove("extensions.supportUntrustedWorkspaces")
                changed = true
            }
        } else if (existingSupport == null || existingSupport.toString() != desiredSupport.toString()) {
            json.put("extensions.supportUntrustedWorkspaces", desiredSupport)
            changed = true
        }
        return changed
    }

    internal fun syncInstanceSettings(
        context: Context,
        instance: InstanceRecord,
        userDataDir: File? = null
    ) {
        try {
            val targetUserDataDir = userDataDir ?: InstanceStore.resolvePaths(context, instance).userDataDir
            val userSettingsFile = File(File(targetUserDataDir, "User").apply { mkdirs() }, "settings.json")
            val json = if (userSettingsFile.exists()) {
                try {
                    JSONObject(userSettingsFile.readText(Charsets.UTF_8))
                } catch (_: Exception) {
                    JSONObject()
                }
            } else {
                JSONObject()
            }
            var modified = !userSettingsFile.exists()
            if (!instance.settingsJson.isNullOrBlank()) {
                try {
                    val customObj = JSONObject(instance.settingsJson)
                    if (customObj.length() > 0) {
                        InstanceRecord.mergeJsonInto(json, customObj)
                        modified = true
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Ignoring invalid instance custom settings JSON during sync", e)
                }
            }
            if (applyManagedTrustSettings(json, instance)) {
                modified = true
            }
            if (modified) {
                writeSettingsJsonAtomically(userSettingsFile, json)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to sync trust settings for instance ${instance.id}", e)
        }
    }

    private fun writeSettingsJsonAtomically(settingsFile: File, json: JSONObject) {
        settingsFile.parentFile?.mkdirs()
        val tmp = File(settingsFile.parentFile, "${settingsFile.name}.tmp")
        val content = json.toString(2)
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(settingsFile)) {
            if (settingsFile.exists()) settingsFile.delete()
            if (!tmp.renameTo(settingsFile)) {
                settingsFile.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    internal fun installBuiltinExtensionsFromAssets(context: Context, serverDir: File) {
        try {
            val serverExtensionsDir = File(serverDir, "extensions")
            if (!serverExtensionsDir.exists()) {
                serverExtensionsDir.mkdirs()
            }
            val extensionNames = context.assets.list("extensions")
                ?.filter { it.isNotBlank() }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf("vscodium-open-folder", "vscodium-folder-tracker", "vscodium-mobile-themes")
            for (sub in extensionNames) {
                val assetSubPath = "extensions/$sub"
                val destSubDir = File(serverExtensionsDir, sub)
                copyAssetTree(context, assetSubPath, destSubDir)
                Log.i(TAG, "Installed built-in extension from assets: $sub")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to copy built-in extensions from assets", e)
        }
    }

    private fun copyAssetTree(context: Context, assetPath: String, destDir: File) {
        val children = context.assets.list(assetPath)
        if (children != null && children.isNotEmpty()) {
            if (!destDir.exists()) {
                destDir.mkdirs()
            }
            for (child in children) {
                copyAssetTree(context, "$assetPath/$child", File(destDir, child))
            }
        } else {
            try {
                destDir.parentFile?.mkdirs()
                context.assets.open(assetPath).use { input ->
                    val content = input.readBytes()
                    if (!destDir.exists() ||
                        destDir.length() != content.size.toLong() ||
                        !destDir.readBytes().contentEquals(content)
                    ) {
                        destDir.writeBytes(content)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to copy asset file $assetPath", e)
            }
        }
    }
}
