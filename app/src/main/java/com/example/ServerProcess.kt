package com.example

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ServerProcess manages the execution, health-check, lifecycle, and retry supervision
 * of the spawned Node.js VSCodium web server child process.
 */
class ServerProcess(
    private val context: Context,
    private val dirs: ServerInstaller.ServerDirs,
    private val onReady: (port: Int, token: String) -> Unit,
    private val onError: (message: String) -> Unit,
    private val onStatus: ((attempt: Int, maxAttempts: Int, message: String) -> Unit)? = null,
    private val instance: InstanceRecord? = null,
    private val onPortAssigned: ((Int) -> Unit)? = null,
    private val includeCliExtensionInstalls: Boolean = true
) {
    companion object {
        const val TAG = "ServerProcess"
        private const val BIND_HOST = "127.0.0.1"
        private const val READINESS_TIMEOUT_MS = ServerRetryPolicy.READINESS_TIMEOUT_MS
        const val RECONNECTION_GRACE_TIME_SECONDS = 10800

        internal fun isServerReadyLogLine(line: String): Boolean =
            line.contains("Extension host agent listening on", ignoreCase = true) ||
                line.contains("Web UI available at", ignoreCase = true)

        internal fun computeMaxOldSpaceMb(totalMemMb: Int, isLowRamDevice: Boolean): Int {
            if (isLowRamDevice || totalMemMb <= 0) return 256
            return (totalMemMb / 8).coerceIn(256, 768)
        }

        internal fun buildServerCommand(
            nodeExecutable: File,
            serverMainJs: File,
            dirs: ServerInstaller.ServerDirs,
            port: Int,
            tokenFile: File,
            instance: InstanceRecord?,
            logWarning: ((String) -> Unit)? = null,
            includeCliExtensionInstalls: Boolean = true
        ): List<String> {
            val cmd = mutableListOf(
                nodeExecutable.absolutePath,
                "--require=${dirs.shimFile.absolutePath}",
                serverMainJs.absolutePath,
                "--host=$BIND_HOST",
                "--port=$port",
                "--connection-token-file=${tokenFile.absolutePath}",
                "--server-data-dir=${dirs.serverDataDir.absolutePath}",
                "--user-data-dir=${dirs.userDataDir.absolutePath}",
                "--extensions-dir=${dirs.extensionsDir.absolutePath}",
                "--reconnection-grace-time=$RECONNECTION_GRACE_TIME_SECONDS",
                "--accept-server-license-terms",
                "--disable-telemetry",
                "--file-watcher-polling=1000"
            )

            val warnings = mutableListOf<String>()
            val openTarget = instance?.resolveOpenTarget { msg -> warnings.add(msg) }
            for (warn in warnings) {
                logWarning?.invoke("[config] $warn")
            }
            when (openTarget?.kind) {
                ActiveFolder.Kind.FOLDER -> cmd.add("--default-folder=${openTarget.path}")
                ActiveFolder.Kind.WORKSPACE_FILE -> cmd.add("--default-workspace=${openTarget.path}")
                null -> Unit
            }

            if (includeCliExtensionInstalls) {
                val extensions = instance?.preinstalledExtensions.orEmpty()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (extensions.isNotEmpty()) {
                    // In out/server-main.js, passing --install-extension exits after CLI install unless --start-server is also set.
                    cmd.add("--start-server")
                    for (extId in extensions) {
                        cmd.add("--install-extension=$extId")
                    }
                }
            }

            return cmd
        }

        internal fun resolveSystemDnsServers(context: Context): String? {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                    ?: return null
                val activeNet = cm.activeNetwork
                val rawNets = buildList {
                    if (activeNet != null) add(activeNet)
                    @Suppress("DEPRECATION")
                    cm.allNetworks.forEach { net ->
                        if (net != activeNet) add(net)
                    }
                }
                val candidates = rawNets.sortedByDescending { net ->
                    val caps = try { cm.getNetworkCapabilities(net) } catch (_: Exception) { null }
                    val hasInternet = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                    val isValidated = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                    val isActive = net == activeNet
                    (if (hasInternet) 4 else 0) + (if (isValidated) 2 else 0) + (if (isActive) 1 else 0)
                }
                val ipv4 = linkedSetOf<String>()
                val ipv6 = linkedSetOf<String>()
                for (net in candidates) {
                    val caps = try { cm.getNetworkCapabilities(net) } catch (_: Exception) { null }
                    if (caps != null && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        continue
                    }
                    val props = try { cm.getLinkProperties(net) } catch (_: Exception) { null } ?: continue
                    val hasNonLinkLocalIpv6 = props.linkAddresses.any { linkAddr ->
                        val a = linkAddr.address
                        a is java.net.Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress
                    }
                    for (addr in props.dnsServers) {
                        if (addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) continue
                        val host = addr.hostAddress?.substringBefore('%')?.trim() ?: continue
                        if (host.isEmpty()) continue
                        if (addr is java.net.Inet4Address) {
                            ipv4.add(host)
                        } else if (hasNonLinkLocalIpv6 && !host.startsWith("fe80:", ignoreCase = true)) {
                            ipv6.add(host)
                        }
                    }
                    if (ipv4.isNotEmpty() || ipv6.isNotEmpty()) break
                }
                val ordered = ipv4.toList() + ipv6.toList()
                ordered.takeIf { it.isNotEmpty() }?.joinToString(",")
            } catch (_: Exception) {
                null
            }
        }

        internal fun writeRuntimeDnsConfig(filesDir: File, dnsServers: String?): File {
            val eDir = File(filesDir, "e").apply { mkdirs() }
            val parsedServers = dnsServers
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() && !it.contains('\n') && !it.contains('\r') }
                .orEmpty()

            val resolvContent = buildString {
                appendLine("# Managed by VSCodium runtime")
                if (parsedServers.isNotEmpty()) {
                    for (srv in parsedServers) {
                        appendLine("nameserver $srv")
                    }
                }
                appendLine("options timeout:2 attempts:2 single-request-reopen ndots:0")
            }
            writeFileAtomicallyIfChanged(File(eDir, "resolv.conf"), resolvContent)
            writeFileAtomicallyIfChanged(
                File(eDir, "nsswitch.conf"),
                "hosts: files dns\nnetworks: files\nservices: files\nprotocols: files\n"
            )
            writeFileAtomicallyIfChanged(
                File(eDir, "host.conf"),
                "multi on\norder hosts,bind\n"
            )
            writeFileAtomicallyIfChanged(
                File(eDir, "gai.conf"),
                "precedence ::ffff:0:0/96 100\n"
            )
            writeFileAtomicallyIfChanged(
                File(eDir, "hosts"),
                "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n"
            )
            writeFileAtomicallyIfChanged(
                File(eDir, "protocols"),
                "ip 0 IP\nicmp 1 ICMP\ntcp 6 TCP\nudp 17 UDP\nipv6 41 IPv6\n"
            )
            writeFileAtomicallyIfChanged(
                File(eDir, "services"),
                "domain 53/tcp\ndomain 53/udp\nhttp 80/tcp\nhttps 443/tcp\nssh 22/tcp\n"
            )

            // Also keep filesDir/etc linked to filesDir/e so generic /etc lookups find the same files
            try {
                val etcLink = File(filesDir, "etc")
                if (!etcLink.exists() || java.nio.file.Files.isSymbolicLink(etcLink.toPath())) {
                    java.nio.file.Files.deleteIfExists(etcLink.toPath())
                    try {
                        android.system.Os.symlink(eDir.absolutePath, etcLink.absolutePath)
                    } catch (_: Throwable) {}
                    if (!java.nio.file.Files.isSymbolicLink(etcLink.toPath()) && !etcLink.exists()) {
                        java.nio.file.Files.createSymbolicLink(etcLink.toPath(), eDir.toPath())
                    }
                }
            } catch (_: Throwable) {}

            return eDir
        }

        private fun writeFileAtomicallyIfChanged(target: File, content: String) {
            try {
                if (target.exists() && target.isFile && target.readText(Charsets.UTF_8) == content) {
                    return
                }
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.writeText(content, Charsets.UTF_8)
                tmp.setReadable(true, false)
                if (!tmp.renameTo(target)) {
                    target.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {}
        }

        internal fun refreshRuntimeDnsConfig(context: Context): String? {
            val dnsServers = resolveSystemDnsServers(context)
            writeRuntimeDnsConfig(context.filesDir, dnsServers)
            return dnsServers
        }

        internal fun writeManagedCurlConfig(
            homeDir: File,
            caCertFile: File?,
            dnsServers: String?
        ) {
            try {
                val curlrc = File(homeDir, ".curlrc")
                val managedHeader = "# Managed by VSCodium runtime"
                if (curlrc.exists() && curlrc.isFile) {
                    val existing = try { curlrc.readText() } catch (_: Exception) { "" }
                    if (existing.isNotEmpty() && !existing.startsWith(managedHeader)) {
                        return
                    }
                }
                val lines = buildList {
                    add(managedHeader)
                    if (caCertFile != null && caCertFile.exists() && caCertFile.length() > 0L) {
                        add("cacert = \"${caCertFile.absolutePath.replace("\"", "\\\"")}\"")
                    }
                    if (!dnsServers.isNullOrBlank()) {
                        add("dns-servers = \"$dnsServers\"")
                    }
                    add("connect-timeout = 15")
                }
                val nextText = lines.joinToString("\n") + "\n"
                if (!curlrc.exists() || curlrc.readText() != nextText) {
                    curlrc.writeText(nextText)
                }
            } catch (_: Exception) {}
        }

        internal fun applyInstanceEnvironment(
            env: MutableMap<String, String>,
            context: Context,
            nativeLibDir: String,
            nodeExecutable: File,
            dirs: ServerInstaller.ServerDirs,
            maxOldSpaceMb: Int,
            isDebuggable: Boolean,
            instance: InstanceRecord?
        ) {
            if (instance != null) {
                for ((k, v) in instance.envVars) {
                    if (!InstanceRecord.isProtectedEnvKey(k)) {
                        env[k] = v
                    }
                }
            }

            ServerInstaller.ensureExtensionsExecutable(dirs.extensionsDir)

            val xdgConfigDir = File(dirs.homeDir, ".config").apply { mkdirs() }
            val xdgDataDir = File(dirs.homeDir, ".local/share").apply { mkdirs() }

            val bashBinary = File(nativeLibDir, "libt_bash.so")
            val effectiveShell = if (bashBinary.exists()) {
                bashBinary.setExecutable(true, false)
                bashBinary.absolutePath
            } else {
                "/system/bin/sh"
            }
            val effectiveCaCert = listOf(dirs.toolsCaCertFile, dirs.caCertFile)
                .firstOrNull { it.exists() && it.length() > 0L }
            val dnsServers = refreshRuntimeDnsConfig(context)
            writeManagedCurlConfig(dirs.homeDir, effectiveCaCert, dnsServers)

            val localBinDir = File(dirs.homeDir, ".local/bin").apply { mkdirs() }
            val pathEntries = buildList {
                add(localBinDir.absolutePath)
                if (dirs.symlinksExecutable && dirs.toolsBinDir.exists()) {
                    add(dirs.toolsBinDir.absolutePath)
                }
                if (nativeLibDir.isNotBlank()) add(nativeLibDir)
                add(dirs.serverDir.absolutePath)
                add("/system/bin")
                add("/system/xbin")
            }

            env["HOME"] = dirs.homeDir.absolutePath
            env.putIfAbsent("CURL_HOME", dirs.homeDir.absolutePath)
            env["TMPDIR"] = dirs.tmpDir.absolutePath
            env["XDG_CONFIG_HOME"] = xdgConfigDir.absolutePath
            env["XDG_DATA_HOME"] = xdgDataDir.absolutePath
            env["SHELL"] = effectiveShell
            env["TERM"] = "xterm-256color"
            env["COLORTERM"] = "truecolor"
            env["LANG"] = "en_US.UTF-8"
            env["PAGER"] = "less"
            env["LESS"] = "-R"
            env["PATH"] = pathEntries.joinToString(File.pathSeparator)
            env["LD_LIBRARY_PATH"] = "$nativeLibDir:${dirs.serverDir.absolutePath}"
            env["TERMINFO"] = dirs.terminfoDir.absolutePath
            env["GIT_EXEC_PATH"] = dirs.gitExecDir.absolutePath
            env["GIT_TEMPLATE_DIR"] = dirs.gitTemplateDir.absolutePath
            env["GIT_CONFIG_NOSYSTEM"] = "1"
            env["OPENSSL_CONF"] = "/dev/null"
            env["RES_OPTIONS"] = "timeout:2 attempts:2 single-request-reopen"
            env["UV_NATIVE_TLS"] = "true"
            env["UV_CACHE_DIR"] = File(dirs.homeDir, ".cache/uv").apply { mkdirs() }.absolutePath
            env["PIP_CACHE_DIR"] = File(dirs.homeDir, ".cache/pip").apply { mkdirs() }.absolutePath
            if (effectiveCaCert != null) {
                env["SSL_CERT_FILE"] = effectiveCaCert.absolutePath
                env["CURL_CA_BUNDLE"] = effectiveCaCert.absolutePath
                env["GIT_SSL_CAINFO"] = effectiveCaCert.absolutePath
                env["NODE_EXTRA_CA_CERTS"] = effectiveCaCert.absolutePath
                env["REQUESTS_CA_BUNDLE"] = effectiveCaCert.absolutePath
                env["PIP_CERT"] = effectiveCaCert.absolutePath
            }
            if (!dnsServers.isNullOrBlank()) {
                env["VSCODIUM_DNS_SERVERS"] = dnsServers
            } else {
                env.remove("VSCODIUM_DNS_SERVERS")
            }
            env["VSCODIUM_NATIVE_LIB_DIR"] = nativeLibDir
            env["VSCODIUM_TOOLS_DIR"] = dirs.toolsDir.absolutePath
            env["VSCODIUM_TOOLS_BIN"] = dirs.toolsBinDir.absolutePath
            val depsRoot = ExtensionDependencyManager.depsRootDir(dirs.homeDir).apply { mkdirs() }
            val depsNodeModules = ExtensionDependencyManager.nodeModulesDir(dirs.homeDir).apply { mkdirs() }
            val depsPythonDir = ExtensionDependencyManager.pythonDepsDir(dirs.homeDir).apply { mkdirs() }
            env["VSCODIUM_DEPS_DIR"] = depsRoot.absolutePath
            env["NODE_PATH"] = prependPathValue(env["NODE_PATH"], depsNodeModules.absolutePath)
            env["PYTHONPATH"] = prependPathValue(env["PYTHONPATH"], depsPythonDir.absolutePath)

            val pythonLibDir = File(dirs.toolsDir, "lib/python3.14")
            val pythonBinary = File(nativeLibDir, "libt_python3.so")
            if (pythonLibDir.exists() || pythonBinary.exists()) {
                env["PYTHONHOME"] = dirs.toolsDir.absolutePath
                env["VSCODIUM_PYTHONHOME"] = dirs.toolsDir.absolutePath
                val preferredPython = if (dirs.symlinksExecutable) {
                    File(dirs.toolsBinDir, "python3").takeIf { it.exists() } ?: pythonBinary
                } else {
                    pythonBinary
                }
                if (preferredPython.exists()) {
                    env["UV_PYTHON"] = preferredPython.absolutePath
                }
            }

            if (dirs.glibcLibDir.exists()) {
                env["VSCODIUM_GLIBC_LIB_DIR"] = dirs.glibcLibDir.absolutePath
            }
            val glibcLdFile = File(nativeLibDir, "libg_ld.so")
            if (glibcLdFile.exists()) {
                glibcLdFile.setExecutable(true, false)
                env["VSCODIUM_GLIBC_LD"] = glibcLdFile.absolutePath
            }
            val vscEnvFile = File(dirs.homeDir, ".vscodium-env.sh")
            if (vscEnvFile.exists()) {
                env["BASH_ENV"] = vscEnvFile.absolutePath
                env["ENV"] = vscEnvFile.absolutePath
            }
            if (!dirs.symlinksExecutable) {
                env["VSCODIUM_FALLBACK_FUNCS"] = "1"
            } else {
                env.remove("VSCODIUM_FALLBACK_FUNCS")
            }
            env["VSCODIUM_SERVER_NODE"] = nodeExecutable.absolutePath
            env["VSCODE_NODE"] = nodeExecutable.absolutePath
            env["VSCODIUM_APP_WORKSPACE_DIR"] = dirs.workspaceDir.absolutePath
            env["VSCODIUM_IPC_DIR"] = dirs.ipcDir.absolutePath
            env["VSCODIUM_FOLDER_EPOCH"] = (instance?.folderEpoch ?: 0).toString()
            val ptySoFile = File(nativeLibDir, "libpty.so")
            env["VSCODIUM_PTY_SO"] = ptySoFile.absolutePath
            env["VSCODIUM_BUNDLED_GLIBC_VERSION"] = ExtensionBinaryCompatibility.BUNDLED_GLIBC_VERSION
            env["NODE_OPTIONS"] = "--require=${dirs.shimFile.absolutePath} --max-old-space-size=$maxOldSpaceMb"
            if (isDebuggable) {
                env["VSCODIUM_DEBUG_TIMING"] = "1"
            }
        }
        internal fun cleanupRuntimeFiles(dirs: ServerInstaller.ServerDirs) {
            try {
                dirs.tmpDir.listFiles()?.forEach { child ->
                    if (child.isFile && (child.name.startsWith("token_") || child.name.endsWith(".tmp") || child.name.endsWith(".sock"))) {
                        child.delete()
                    }
                }
            } catch (_: Exception) {}
            try {
                listOf(
                    "pick-folder.req",
                    "pick-folder.req.tmp",
                    "pick-folder.res",
                    "pick-folder.res.tmp",
                    "open-url.req",
                    "open-url.req.tmp",
                    "native-exec-error.req",
                    "native-exec-error.req.tmp",
                    "missing-dep.req",
                    "missing-dep.req.tmp"
                ).forEach { name -> File(dirs.ipcDir, name).delete() }
            } catch (_: Exception) {}
        }

        private fun prependPathValue(existing: String?, prefix: String): String {
            val parts = existing.orEmpty().split(File.pathSeparator).filter { it.isNotBlank() && it != prefix }
            return (listOf(prefix) + parts).joinToString(File.pathSeparator)
        }
    }

    private var process: Process? = null
    private var job: Job? = null
    private val isRunning = AtomicBoolean(false)
    private val isStoppedExplicitly = AtomicBoolean(false)
    private val runEpoch = AtomicInteger(0)
    private var crashCount = 0
    private val logBuffer = mutableListOf<String>()

    @Volatile
    var currentPort: Int = 0
        private set

    @Volatile
    var currentToken: String = ""
        private set

    fun getLogTail(maxLines: Int = 30): String {
        val inMemory = synchronized(logBuffer) {
            if (logBuffer.isNotEmpty()) logBuffer.takeLast(maxLines).joinToString("\n") else ""
        }
        if (inMemory.isNotBlank()) return inMemory

        return try {
            val logFile = File(dirs.serverDataDir, "server.log")
            if (logFile.exists()) {
                logFile.readLines().takeLast(maxLines).joinToString("\n")
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    internal fun appendLogForTesting(line: String) {
        appendLog(line)
    }

    private fun appendLog(line: String) {
        val sanitized = if (currentToken.isNotBlank()) line.replace(currentToken, "[REDACTED_TOKEN]") else line
        synchronized(logBuffer) {
            if (logBuffer.size > 150) logBuffer.removeAt(0)
            logBuffer.add(sanitized)
        }
        try {
            val logFile = File(dirs.serverDataDir, "server.log")
            logFile.appendText("$sanitized\n")
        } catch (_: Exception) {}
    }

    fun start(scope: CoroutineScope) {
        if (isRunning.getAndSet(true)) {
            Log.w(TAG, "ServerProcess already running.")
            return
        }
        isStoppedExplicitly.set(false)
        crashCount = 0
        val epoch = runEpoch.incrementAndGet()
        job = scope.launch(Dispatchers.IO) {
            runServerLoop(epoch)
        }
    }

    fun stop() {
        runEpoch.incrementAndGet()
        isStoppedExplicitly.set(true)
        isRunning.set(false)
        job?.cancel()

        process?.let { p ->
            try {
                Log.i(TAG, "Sending SIGTERM to server process...")
                p.destroy()
                val exited = p.waitFor(5, TimeUnit.SECONDS)
                if (!exited) {
                    Log.w(TAG, "Server process did not exit in 5s, destroying forcibly...")
                    p.destroyForcibly()
                    p.waitFor(1, TimeUnit.SECONDS)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping server process", e)
            }
        }
        process = null
        currentPort = 0
        currentToken = ""
        cleanupRuntimeFiles(dirs)
    }

    fun isProcessAlive(): Boolean = process?.isAlive == true

    fun probeCurrentHealth(): Boolean {
        val port = currentPort
        val token = currentToken
        if (port <= 0 || token.isBlank()) return false
        return checkServerHealth(port, token)
    }

    private suspend fun runServerLoop(epoch: Int) {
        var lastErrorMessage = ""
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        while (!isStoppedExplicitly.get() && runEpoch.get() == epoch && crashCount < ServerRetryPolicy.MAX_RETRIES) {
            val attemptNumber = crashCount + 1
            try {
                val configuredPort = instance?.effectiveStablePort() ?: 0
                val preferredPort = if (attemptNumber == 1) configuredPort else 0
                val port = allocatePort(preferredPort)
                currentPort = port
                if (configuredPort > 0 && port != configuredPort) {
                    val notice = "[origin] Stable port $configuredPort busy; reassigned to $port (IndexedDB origin changed, server user-data preserved)"
                    Log.w(TAG, notice)
                    appendLog(notice)
                }
                if (port != configuredPort) {
                    onPortAssigned?.invoke(port)
                }

                val tokenBytes = ByteArray(16)
                SecureRandom().nextBytes(tokenBytes)
                val token = tokenBytes.joinToString("") { "%02x".format(it) }
                currentToken = token

                val tokenFile = File(dirs.tmpDir, "token_$port.txt")
                tokenFile.writeText(token)
                tokenFile.setReadable(false, false)
                tokenFile.setReadable(true, true)
                tokenFile.setWritable(false, false)
                tokenFile.setWritable(true, true)

                val nativeLibDir = context.applicationInfo.nativeLibraryDir
                val candidateNodes = listOf(
                    File(nativeLibDir, "libnode.so"),
                    File(dirs.serverDir, "node"),
                    File(dirs.serverDir, "bin/node"),
                    File(context.filesDir, "node"),
                    File(context.filesDir, "bin/node")
                )

                var nodeExecutable: File? = null
                for (candidate in candidateNodes) {
                    if (candidate.exists()) {
                        candidate.setExecutable(true, false)
                        if (candidate.canExecute()) {
                            nodeExecutable = candidate
                            Log.i(TAG, "Selected Node executable: ${candidate.absolutePath}")
                            break
                        }
                    }
                }

                if (nodeExecutable == null || !nodeExecutable.exists() || !nodeExecutable.canExecute()) {
                    val msg = "Node.js executable not found or not executable in nativeLibraryDir ($nativeLibDir)"
                    Log.e(TAG, msg)
                    CrashLogger.log(context, "SERVER_FATAL", msg)
                    isRunning.set(false)
                    onError(msg)
                    return
                }

                val serverMainJs = File(dirs.serverDir, "out/server-main.js")
                if (!serverMainJs.exists()) {
                    val msg = "Server main entry file not found at: ${serverMainJs.absolutePath}"
                    Log.e(TAG, msg)
                    CrashLogger.log(context, "SERVER_FATAL", msg)
                    isRunning.set(false)
                    onError(msg)
                    return
                }

                runNodeVersionDiagnostic(nodeExecutable)

                onStatus?.invoke(
                    attemptNumber,
                    ServerRetryPolicy.MAX_RETRIES,
                    if (attemptNumber == 1) "Connecting to editor..." else "Restarting editor server (attempt $attemptNumber/${ServerRetryPolicy.MAX_RETRIES})..."
                )

                val (_, deviceMaxMb) = InstanceRecord.getDeviceRamBoundsMb(context)
                val maxOldSpaceMb = instance?.nodeMemoryMb
                    ?.coerceIn(InstanceRecord.MIN_NODE_MEMORY_MB, deviceMaxMb)
                    ?: calculateMaxOldSpaceSize()
                val command = buildServerCommand(
                    nodeExecutable = nodeExecutable,
                    serverMainJs = serverMainJs,
                    dirs = dirs,
                    port = port,
                    tokenFile = tokenFile,
                    instance = instance,
                    logWarning = { warn -> appendLog(warn) },
                    includeCliExtensionInstalls = includeCliExtensionInstalls
                )

                Log.i(TAG, "Spawning server on port $port (attempt $attemptNumber/${ServerRetryPolicy.MAX_RETRIES})")

                val processBuilder = ProcessBuilder(command)
                processBuilder.directory(dirs.serverDir)

                val env = processBuilder.environment()
                applyInstanceEnvironment(
                    env = env,
                    context = context,
                    nativeLibDir = nativeLibDir,
                    nodeExecutable = nodeExecutable,
                    dirs = dirs,
                    maxOldSpaceMb = maxOldSpaceMb,
                    isDebuggable = isDebuggable,
                    instance = instance
                )
                val ptySoFile = File(nativeLibDir, "libpty.so")
                if (!ptySoFile.exists()) {
                    Log.w(TAG, "libpty.so missing in $nativeLibDir — integrated terminal PTY will be unavailable unless built with NDK")
                    appendLog("[pty-check] Warning: libpty.so missing in $nativeLibDir")
                }

                val spawnStartMs = System.currentTimeMillis()
                val proc = processBuilder.start()
                process = proc

                val isReady = AtomicBoolean(false)
                val readinessTimedOut = AtomicBoolean(false)
                val readyAtMs = AtomicLong(0L)
                val stderrBuffer = mutableListOf<String>()

                fun markReadyIfNeeded(source: String) {
                    if (isStoppedExplicitly.get() || runEpoch.get() != epoch) return
                    if (isReady.compareAndSet(false, true)) {
                        val nowReady = System.currentTimeMillis()
                        readyAtMs.set(nowReady)
                        val elapsed = nowReady - spawnStartMs
                        Log.i(TAG, "Server ready via $source in ${elapsed}ms on port $port")
                        if (isDebuggable) {
                            appendLog("[Timing] server_ready_ms=$elapsed source=$source port=$port")
                        }
                        onReady(port, token)
                    }
                }

                val ioScope = CoroutineScope(Dispatchers.IO)
                val logJob = ioScope.launch {
                    val reader = BufferedReader(InputStreamReader(proc.inputStream))
                    val errReader = BufferedReader(InputStreamReader(proc.errorStream))

                    launch {
                        try {
                            errReader.forEachLine { line ->
                                Log.e(TAG, "[Server stderr] $line")
                                appendLog("[stderr] $line")
                                synchronized(stderrBuffer) {
                                    if (stderrBuffer.size > 50) stderrBuffer.removeAt(0)
                                    stderrBuffer.add(line)
                                }
                            }
                        } catch (_: Exception) {}
                    }

                    try {
                        reader.forEachLine { line ->
                            Log.i(TAG, "[Server stdout] $line")
                            appendLog("[stdout] $line")
                            if (isServerReadyLogLine(line)) {
                                markReadyIfNeeded("stdout")
                            }
                        }
                    } catch (_: Exception) {}
                }

                val pollJob = ioScope.launch {
                    var delayMs = 200L
                    while (!isReady.get() && !isStoppedExplicitly.get() && runEpoch.get() == epoch &&
                        (System.currentTimeMillis() - spawnStartMs) < READINESS_TIMEOUT_MS
                    ) {
                        delay(delayMs)
                        delayMs = (delayMs * 1.4).toLong().coerceAtMost(1500L)

                        if (!proc.isAlive) break
                        if (checkServerHealth(port, token)) {
                            markReadyIfNeeded("http_probe")
                            break
                        }
                    }

                    // If the server hung past the readiness deadline without becoming reachable, kill it cleanly so supervision recovers.
                    if (!isReady.get() && !isStoppedExplicitly.get() && runEpoch.get() == epoch && proc.isAlive) {
                        readinessTimedOut.set(true)
                        Log.w(TAG, "Server did not become ready within ${READINESS_TIMEOUT_MS}ms; terminating hung process")
                        appendLog("[watchdog] Readiness timeout after ${READINESS_TIMEOUT_MS}ms; terminating process")
                        proc.destroyForcibly()
                    }
                }

                val exitCode = proc.waitFor()
                val exitAtMs = System.currentTimeMillis()
                pollJob.cancel()
                withTimeoutOrNull(500L) { logJob.join() }
                logJob.cancel()

                val stderrSnapshot = synchronized(stderrBuffer) { stderrBuffer.joinToString("\n") }
                val lastErr = synchronized(stderrBuffer) { stderrBuffer.lastOrNull() ?: "" }
                Log.i(TAG, "Server process exited with code $exitCode. Last stderr line: $lastErr")

                lastErrorMessage = when {
                    readinessTimedOut.get() -> "Server timed out starting up (${READINESS_TIMEOUT_MS / 1000}s)"
                    lastErr.isNotBlank() -> lastErr
                    else -> "Exit code $exitCode"
                }

                if (isStoppedExplicitly.get() || runEpoch.get() != epoch) {
                    return
                }

                if (exitCode != 0 || readinessTimedOut.get()) {
                    CrashLogger.log(
                        context,
                        "SERVER_EXIT",
                        "Server exited unexpectedly exitCode=$exitCode port=$port timedOut=${readinessTimedOut.get()} lastErr=$lastErr"
                    )
                }

                // Reset retry counter if the server previously ran stably for >= HEALTHY_UPTIME_RESET_MS.
                val settledReadyAt = readyAtMs.get()
                if (ServerRetryPolicy.shouldResetCrashCounter(settledReadyAt, exitAtMs)) {
                    Log.i(TAG, "Resetting crash counter after healthy uptime (${(exitAtMs - settledReadyAt) / 1000}s)")
                    crashCount = 0
                }

                val failureKind = ServerRetryPolicy.classifyFailure(
                    exitCode = exitCode,
                    stderrTail = stderrSnapshot,
                    serverMainExists = serverMainJs.exists(),
                    nodeExecutableValid = nodeExecutable.exists() && nodeExecutable.canExecute()
                )
                if (failureKind == ServerRetryPolicy.FailureKind.PERMANENT) {
                    Log.e(TAG, "Permanent server failure detected (exit=$exitCode); aborting retries.")
                    CrashLogger.log(context, "SERVER_FATAL", "Permanent server failure exitCode=$exitCode: $lastErrorMessage")
                    isRunning.set(false)
                    onError("Server cannot start: $lastErrorMessage")
                    return
                }

                crashCount++
                if (crashCount < ServerRetryPolicy.MAX_RETRIES) {
                    val backoffMs = ServerRetryPolicy.computeBackoffMs(crashCount)
                    Log.w(TAG, "Transient server failure #$crashCount; backing off ${backoffMs}ms...")
                    onStatus?.invoke(
                        crashCount + 1,
                        ServerRetryPolicy.MAX_RETRIES,
                        "Reconnecting to editor server (retry ${crashCount + 1}/${ServerRetryPolicy.MAX_RETRIES})..."
                    )
                    delay(backoffMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErrorMessage = e.message ?: e.toString()
                Log.e(TAG, "Error in server process execution", e)
                CrashLogger.log(context, "SERVER_EXCEPTION", "Server execution exception: $lastErrorMessage", e)
                if (!isStoppedExplicitly.get() && runEpoch.get() == epoch) {
                    crashCount++
                    if (crashCount < ServerRetryPolicy.MAX_RETRIES) {
                        val backoffMs = ServerRetryPolicy.computeBackoffMs(crashCount)
                        delay(backoffMs)
                    }
                }
            }
        }

        if (crashCount >= ServerRetryPolicy.MAX_RETRIES && !isStoppedExplicitly.get() && runEpoch.get() == epoch) {
            isRunning.set(false)
            val details = if (lastErrorMessage.isNotBlank()) {
                "Server crashed repeatedly (${ServerRetryPolicy.MAX_RETRIES} attempts). Last error: $lastErrorMessage"
            } else {
                "Server crashed repeatedly (${ServerRetryPolicy.MAX_RETRIES} attempts). Check Server Log for details."
            }
            CrashLogger.log(context, "SERVER_FATAL", details)
            onError(details)
        }
    }

    private fun runNodeVersionDiagnostic(nodeFile: File) {
        try {
            Log.i(TAG, "Running Node diagnostic on ${nodeFile.absolutePath}")
            val pb = ProcessBuilder(nodeFile.absolutePath, "-v")
            pb.environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
            pb.environment()["OPENSSL_CONF"] = "/dev/null"
            val p = pb.start()
            val reader = BufferedReader(InputStreamReader(p.inputStream))
            val ver = reader.readLine() ?: "unknown"
            p.waitFor(2, TimeUnit.SECONDS)
            Log.i(TAG, "Node Version: $ver")
        } catch (e: Exception) {
            Log.w(TAG, "Node version diagnostic failed: ${e.message}")
        }
    }

    private fun allocatePort(preferredPort: Int): Int {
        if (preferredPort in 1024..65535) {
            try {
                return ServerSocket(preferredPort, 1, InetAddress.getByName(BIND_HOST)).use { it.localPort }
            } catch (_: Exception) {
                Log.w(TAG, "Preferred port $preferredPort busy; allocating ephemeral port")
            }
        }
        return ServerSocket(0, 1, InetAddress.getByName(BIND_HOST)).use { it.localPort }
    }

    private fun checkServerHealth(port: Int, token: String): Boolean {
        val hosts = listOf("127.0.0.1", "localhost")
        for (host in hosts) {
            try {
                val url = URL("http://$host:$port/version")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 1000
                conn.readTimeout = 1000
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..399) return true
            } catch (_: Exception) {
                try {
                    val url = URL("http://$host:$port/?tkn=$token")
                    val conn = url.openConnection() as HttpURLConnection
                    conn.connectTimeout = 1000
                    conn.readTimeout = 1000
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code in 200..399) return true
                } catch (_: Exception) {
                    // Continue
                }
            }
        }
        return false
    }

    private fun calculateMaxOldSpaceSize(): Int {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            val totalMb = (memInfo.totalMem / (1024 * 1024)).toInt()
            computeMaxOldSpaceMb(totalMb, am.isLowRamDevice)
        } catch (_: Exception) {
            512
        }
    }
}
