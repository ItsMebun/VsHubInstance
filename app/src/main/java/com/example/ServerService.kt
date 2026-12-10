package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Supervises up to [MAX_RUNNING_INSTANCES] concurrent VSCodium Node.js server instances
 * under a single foreground service notification.
 */
class ServerService : Service() {
    companion object {
        const val TAG = "ServerService"
        const val CHANNEL_ID = "vscodium_server_channel"
        const val NOTIFICATION_ID = 1001
        const val MAX_RUNNING_INSTANCES = 2

        const val ACTION_START = "com.example.vscodium.ACTION_START"
        const val ACTION_STOP = "com.example.vscodium.ACTION_STOP"
        const val EXTRA_INSTANCE_ID = "extra_instance_id"

        fun startIntent(context: Context, instanceId: String? = null): Intent {
            return Intent(context, ServerService::class.java).apply {
                action = ACTION_START
                if (!instanceId.isNullOrBlank()) {
                    putExtra(EXTRA_INSTANCE_ID, instanceId)
                }
            }
        }

        fun stopIntent(context: Context, instanceId: String? = null): Intent {
            return Intent(context, ServerService::class.java).apply {
                action = ACTION_STOP
                if (!instanceId.isNullOrBlank()) {
                    putExtra(EXTRA_INSTANCE_ID, instanceId)
                }
            }
        }
    }

    sealed class ServerState {
        data object Idle : ServerState()
        data class Installing(
            val message: String,
            val progressFraction: Float? = null,
            val detail: String = ""
        ) : ServerState()
        data class ReconcileError(
            val extensionId: String,
            val extensionName: String,
            val message: String,
            val isOffline: Boolean = false,
            val isRateLimited: Boolean = false
        ) : ServerState()
        data class Starting(
            val port: Int,
            val attempt: Int = 1,
            val maxAttempts: Int = ServerRetryPolicy.MAX_RETRIES,
            val message: String = "Connecting to editor..."
        ) : ServerState()
        data class Ready(val port: Int, val token: String) : ServerState()
        data class Error(val message: String) : ServerState()
        data object Stopped : ServerState()

        fun isActive(): Boolean =
            this is Installing || this is ReconcileError || this is Starting || this is Ready
    }

    sealed class StartResult {
        data object StartedOrReconnected : StartResult()
        data object LimitReached : StartResult()
        data object NotFound : StartResult()
    }

    private class ManagedInstance(
        val instanceId: String,
        val generation: AtomicInteger = AtomicInteger(0),
        var state: ServerState = ServerState.Idle,
        var process: ServerProcess? = null,
        var launchJob: Job? = null,
        var stopJob: Job? = null,
        var reconcileJob: Job? = null,
        var pendingReconcilePrompt: CompletableDeferred<ExtensionInstaller.ReconcileDecision>? = null
    )

    inner class LocalBinder : Binder() {
        fun getService(): ServerService = this@ServerService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val stateLock = Any()
    private val managedInstances = linkedMapOf<String, ManagedInstance>()

    private val _instanceStates = MutableStateFlow<Map<String, ServerState>>(emptyMap())
    val instanceStates: StateFlow<Map<String, ServerState>> = _instanceStates.asStateFlow()

    private val _serverState = MutableStateFlow<ServerState>(ServerState.Idle)
    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()

    private val _instanceStoreRevision = MutableStateFlow(0L)
    val instanceStoreRevision: StateFlow<Long> = _instanceStoreRevision.asStateFlow()

    internal var openVsxClient: OpenVsxClient = OpenVsxClient()

    @Volatile
    private var isServiceDestroyed: Boolean = false

    @Volatile
    private var dnsNetworkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        createNotificationChannel()
        serviceScope.launch(Dispatchers.IO) {
            if (!isServiceDestroyed) {
                registerDnsNetworkCallback()
            }
        }
    }

    private fun refreshDnsAsync() {
        serviceScope.launch(Dispatchers.IO) {
            ServerProcess.refreshRuntimeDnsConfig(applicationContext)
        }
    }

    private fun registerDnsNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refreshDnsAsync()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    refreshDnsAsync()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    refreshDnsAsync()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(callback)
                dnsNetworkCallback = callback
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to register DNS network callback", t)
        }
    }

    private fun unregisterDnsNetworkCallback() {
        val cb = dnsNetworkCallback ?: return
        dnsNetworkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val instanceId = intent?.getStringExtra(EXTRA_INSTANCE_ID)?.takeIf { it.isNotBlank() }
        when (intent?.action) {
            ACTION_STOP -> {
                if (instanceId != null) {
                    Log.i(TAG, "Stopping instance $instanceId via ACTION_STOP")
                    stopInstance(instanceId)
                } else {
                    Log.i(TAG, "Stopping all instances via ACTION_STOP")
                    stopAllInstances()
                }
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (instanceId != null) {
                    startForegroundServiceMinimal()
                    startInstance(instanceId)
                } else if (activeInstanceCount() == 0) {
                    stopForegroundAndSelf()
                    return START_NOT_STICKY
                } else {
                    startForegroundServiceMinimal()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun activeInstanceCount(): Int {
        synchronized(stateLock) {
            return managedInstances.values.count { it.state.isActive() }
        }
    }

    fun isInstanceActive(instanceId: String): Boolean {
        synchronized(stateLock) {
            return managedInstances[instanceId]?.state?.isActive() == true
        }
    }

    fun getState(instanceId: String): ServerState {
        synchronized(stateLock) {
            return managedInstances[instanceId]?.state ?: ServerState.Idle
        }
    }

    fun canStartAnother(instanceId: String): Boolean {
        synchronized(stateLock) {
            val current = managedInstances[instanceId]
            if (current != null && current.state.isActive()) return true
            val activeCount = managedInstances.values.count { it.state.isActive() }
            return activeCount < MAX_RUNNING_INSTANCES
        }
    }

    /**
     * Starts [instanceId] or returns [StartResult.StartedOrReconnected] if it is already running/starting.
     * Enforces [MAX_RUNNING_INSTANCES] across distinct instances.
     */
    fun startInstance(
        instanceId: String,
        recordOverride: InstanceRecord? = null,
        processLauncher: ((ManagedInstanceHandle, InstanceRecord) -> Unit)? = null
    ): StartResult {
        val record = recordOverride ?: InstanceStore.findById(applicationContext, instanceId)
            ?: return StartResult.NotFound

        val managed: ManagedInstance
        val gen: Int
        val staleProcessToStop: ServerProcess?
        val staleLaunchJob: Job?
        synchronized(stateLock) {
            val existing = managedInstances[instanceId]
            if (existing != null && existing.state.isActive()) {
                return StartResult.StartedOrReconnected
            }
            val activeCount = managedInstances.values.count { it.state.isActive() }
            if (activeCount >= MAX_RUNNING_INSTANCES) {
                return StartResult.LimitReached
            }
            managed = existing ?: ManagedInstance(instanceId).also { managedInstances[instanceId] = it }
            gen = managed.generation.incrementAndGet()
            staleLaunchJob = managed.launchJob
            managed.launchJob = null
            managed.reconcileJob?.cancel()
            managed.reconcileJob = null
            managed.pendingReconcilePrompt?.cancel()
            managed.pendingReconcilePrompt = null
            staleProcessToStop = managed.process
            managed.process = null
            managed.state = ServerState.Installing("Preparing instance")
            publishStatesLocked()
        }
        staleLaunchJob?.cancel()
        if (staleProcessToStop != null) {
            val prevStop = synchronized(stateLock) { managed.stopJob }
            val stopPending = CoroutineScope(Dispatchers.IO).launch {
                prevStop?.join()
                staleProcessToStop.stop()
            }
            synchronized(stateLock) {
                managed.stopJob = stopPending
            }
        }

        startForegroundServiceMinimal()

        if (processLauncher != null) {
            processLauncher(ManagedInstanceHandle(instanceId, gen), record)
            return StartResult.StartedOrReconnected
        }

        managed.launchJob = serviceScope.launch {
            val pendingStop = synchronized(stateLock) { managed.stopJob }
            pendingStop?.join()
            if (managed.generation.get() != gen) return@launch

            val installResult = withContext(Dispatchers.IO) {
                ServerInstaller.ensureInstalled(applicationContext, record)
            }

            if (managed.generation.get() != gen) return@launch

            when (installResult) {
                is ServerInstaller.InstallResult.Error -> {
                    updateInstanceState(instanceId, gen, ServerState.Error(installResult.message))
                }
                is ServerInstaller.InstallResult.Success -> {
                    val dirs = installResult.dirs
                    var lastPublishedPct = -1
                    var lastStageText = ""
                    val reconcileResult = withContext(Dispatchers.IO) {
                        ExtensionInstaller.reconcile(
                            context = applicationContext,
                            instance = record,
                            extensionsDir = dirs.extensionsDir,
                            tmpDir = dirs.tmpDir,
                            openVsxClient = openVsxClient,
                            persistToStore = true,
                            onStage = { stageLabel, fraction, detail ->
                                val pctInt = fraction?.let { (it * 100f).toInt().coerceIn(0, 100) } ?: -1
                                if (stageLabel != lastStageText || pctInt != lastPublishedPct) {
                                    lastStageText = stageLabel
                                    lastPublishedPct = pctInt
                                    updateInstanceState(
                                        instanceId,
                                        gen,
                                        ServerState.Installing(
                                            message = stageLabel,
                                            progressFraction = fraction,
                                            detail = detail
                                        )
                                    )
                                }
                            },
                            onFailurePrompt = { extId, extName, msg, isOffline, isRateLimited ->
                                val deferred = CompletableDeferred<ExtensionInstaller.ReconcileDecision>()
                                val registered = synchronized(stateLock) {
                                    val m = managedInstances[instanceId]
                                    if (m == null || m.generation.get() != gen) {
                                        false
                                    } else {
                                        m.pendingReconcilePrompt = deferred
                                        m.state = ServerState.ReconcileError(
                                            extensionId = extId,
                                            extensionName = extName,
                                            message = msg,
                                            isOffline = isOffline,
                                            isRateLimited = isRateLimited
                                        )
                                        publishStatesLocked()
                                        true
                                    }
                                }
                                if (!registered) {
                                    ExtensionInstaller.ReconcileDecision.CANCEL
                                } else {
                                    try {
                                        deferred.await()
                                    } finally {
                                        synchronized(stateLock) {
                                            val m = managedInstances[instanceId]
                                            if (m != null && m.pendingReconcilePrompt === deferred) {
                                                m.pendingReconcilePrompt = null
                                            }
                                        }
                                    }
                                }
                            }
                        )
                    }

                    if (managed.generation.get() != gen) return@launch

                    val updatedRecord = when (reconcileResult) {
                        is ExtensionInstaller.ReconcileResult.Success -> {
                            _instanceStoreRevision.update { it + 1L }
                            reconcileResult.updatedRecord
                        }
                        ExtensionInstaller.ReconcileResult.Cancelled -> {
                            updateInstanceState(instanceId, gen, ServerState.Stopped)
                            return@launch
                        }
                    }

                    withContext(Dispatchers.IO) {
                        ServerInstaller.syncInstanceSettings(
                            context = applicationContext,
                            instance = updatedRecord,
                            userDataDir = dirs.userDataDir
                        )
                        try {
                            val openTarget = updatedRecord.resolveOpenTarget()
                            val workspaceDir = when (openTarget?.kind) {
                                ActiveFolder.Kind.FOLDER -> File(openTarget.path)
                                ActiveFolder.Kind.WORKSPACE_FILE -> File(openTarget.path).parentFile
                                null -> dirs.workspaceDir
                            }
                            ExtensionDependencyManager.reconcileExtensionDependencies(
                                context = applicationContext,
                                dirs = dirs,
                                workspaceDir = workspaceDir
                            ) { stageMsg, detail ->
                                if (managed.generation.get() == gen) {
                                    updateInstanceState(
                                        instanceId,
                                        gen,
                                        ServerState.Installing(
                                            message = stageMsg,
                                            detail = detail
                                        )
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Auto-dependency reconciliation skipped for ${updatedRecord.id}: ${e.message}")
                        }
                    }

                    updateInstanceState(instanceId, gen, ServerState.Installing("Starting VSCodium"))

                    val proc = ServerProcess(
                        context = applicationContext,
                        dirs = dirs,
                        onReady = { port, token ->
                            serviceScope.launch {
                                InstanceStore.touchLastActive(applicationContext, updatedRecord.id)
                                updateInstanceState(instanceId, gen, ServerState.Ready(port, token))
                            }
                        },
                        onError = { errorMsg ->
                            serviceScope.launch {
                                updateInstanceState(instanceId, gen, ServerState.Error(errorMsg))
                            }
                        },
                        onStatus = { attempt, maxAttempts, message ->
                            serviceScope.launch {
                                synchronized(stateLock) {
                                    val m = managedInstances[instanceId] ?: return@launch
                                    if (m.generation.get() == gen && m.state !is ServerState.Ready) {
                                        val port = m.process?.currentPort ?: 0
                                        m.state = ServerState.Starting(port, attempt, maxAttempts, message)
                                        publishStatesLocked()
                                    }
                                }
                            }
                        },
                        instance = updatedRecord,
                        onPortAssigned = { assignedPort ->
                            InstanceStore.updatePortIfNeeded(applicationContext, updatedRecord.id, assignedPort)
                        },
                        includeCliExtensionInstalls = false
                    )

                    val stillCurrent = synchronized(stateLock) {
                        val m = managedInstances[instanceId]
                        if (m != null && m.generation.get() == gen) {
                            m.process = proc
                            true
                        } else {
                            false
                        }
                    }
                    if (stillCurrent) {
                        proc.start(serviceScope)
                        updateInstanceState(
                            instanceId,
                            gen,
                            ServerState.Starting(proc.currentPort, message = "Starting VSCodium")
                        )
                    }
                }
            }
        }
        return StartResult.StartedOrReconnected
    }

    inner class ManagedInstanceHandle(
        private val instanceId: String,
        private val generation: Int
    ) {
        fun markReady(port: Int, token: String) {
            updateInstanceState(instanceId, generation, ServerState.Ready(port, token))
        }

        fun markError(message: String) {
            updateInstanceState(instanceId, generation, ServerState.Error(message))
        }
    }

    fun respondToReconcileFailure(
        instanceId: String,
        decision: ExtensionInstaller.ReconcileDecision
    ) {
        val deferred = synchronized(stateLock) {
            val m = managedInstances[instanceId]
            val p = m?.pendingReconcilePrompt
            if (decision == ExtensionInstaller.ReconcileDecision.CANCEL && m != null) {
                m.pendingReconcilePrompt = null
            }
            p
        }
        deferred?.complete(decision)
        if (decision == ExtensionInstaller.ReconcileDecision.CANCEL) {
            stopInstance(instanceId)
        }
    }

    fun stopInstance(instanceId: String) {
        val processToStop: ServerProcess?
        val jobToCancel: Job?
        val reconcileToCancel: Job?
        val prevStopJob: Job?
        val promptToCancel: CompletableDeferred<ExtensionInstaller.ReconcileDecision>?
        val remainingActive: Int
        synchronized(stateLock) {
            val m = managedInstances[instanceId] ?: return
            m.generation.incrementAndGet()
            jobToCancel = m.launchJob
            m.launchJob = null
            reconcileToCancel = m.reconcileJob
            m.reconcileJob = null
            prevStopJob = m.stopJob
            promptToCancel = m.pendingReconcilePrompt
            m.pendingReconcilePrompt = null
            processToStop = m.process
            m.process = null
            m.state = ServerState.Stopped
            publishStatesLocked()
            remainingActive = managedInstances.values.count { it.state.isActive() }
        }
        promptToCancel?.cancel()
        jobToCancel?.cancel()
        reconcileToCancel?.cancel()

        if (remainingActive == 0) {
            detachForegroundNotification()
        } else {
            startForegroundServiceMinimal()
        }

        val appCtx = applicationContext
        val pending = CoroutineScope(Dispatchers.IO).launch {
            try {
                prevStopJob?.join()
                processToStop?.stop()
                InstanceStore.findById(appCtx, instanceId)?.let { rec ->
                    val ipcDir = InstanceStore.resolvePaths(appCtx, rec).ipcDir
                    FolderPickerIpc.readActiveFolderReport(ipcDir)?.let { report ->
                        InstanceStore.updateActiveFolder(
                            appCtx,
                            instanceId,
                            report.folder,
                            report.epoch
                        )
                    }
                }
                InstanceStore.touchLastActive(appCtx, instanceId)
            } finally {
                if (activeInstanceCount() == 0 && !isServiceDestroyed) {
                    serviceScope.launch {
                        if (activeInstanceCount() == 0 && !isServiceDestroyed) {
                            stopForegroundAndSelf()
                        }
                    }
                }
            }
        }
        synchronized(stateLock) {
            managedInstances[instanceId]?.stopJob = pending
        }
    }

    suspend fun stopInstanceAndAwait(instanceId: String) {
        stopInstance(instanceId)
        val pendingStop = synchronized(stateLock) { managedInstances[instanceId]?.stopJob }
        pendingStop?.join()
    }

    fun onInstanceConfigUpdated(instanceId: String) {
        val gen: Int
        val isActiveNow: Boolean
        val prevReconcile: Job?
        synchronized(stateLock) {
            val m = managedInstances[instanceId] ?: return
            isActiveNow = m.state.isActive()
            if (!isActiveNow) return
            gen = m.generation.get()
            prevReconcile = m.reconcileJob
        }
        prevReconcile?.cancel()
        val appCtx = applicationContext
        val job = serviceScope.launch(Dispatchers.IO) {
            val record = InstanceStore.findById(appCtx, instanceId) ?: return@launch
            val dirs = when (val ensure = ServerInstaller.ensureInstalled(appCtx, record)) {
                is ServerInstaller.InstallResult.Success -> ensure.dirs
                is ServerInstaller.InstallResult.Error -> return@launch
            }
            val stillCurrent = synchronized(stateLock) {
                managedInstances[instanceId]?.generation?.get() == gen
            }
            if (!stillCurrent) return@launch
            val reconcileResult = ExtensionInstaller.reconcile(
                context = appCtx,
                instance = record,
                extensionsDir = dirs.extensionsDir,
                tmpDir = dirs.tmpDir,
                openVsxClient = openVsxClient,
                persistToStore = true
            )
            val syncedRecord = when (reconcileResult) {
                is ExtensionInstaller.ReconcileResult.Success -> reconcileResult.updatedRecord
                ExtensionInstaller.ReconcileResult.Cancelled -> record
            }
            ServerInstaller.syncInstanceSettings(
                context = appCtx,
                instance = syncedRecord,
                userDataDir = dirs.userDataDir
            )
            if (reconcileResult is ExtensionInstaller.ReconcileResult.Success) {
                _instanceStoreRevision.update { it + 1L }
            }
        }
        synchronized(stateLock) {
            val m = managedInstances[instanceId]
            if (m != null && m.generation.get() == gen) {
                m.reconcileJob = job
            } else {
                job.cancel()
            }
        }
    }

    suspend fun awaitPendingReconcile(instanceId: String) {
        val job = synchronized(stateLock) { managedInstances[instanceId]?.reconcileJob }
        job?.join()
    }

    fun restartInstance(instanceId: String): StartResult {
        val processToStop: ServerProcess?
        val jobToCancel: Job?
        val reconcileToCancel: Job?
        synchronized(stateLock) {
            val m = managedInstances[instanceId]
            if (m != null) {
                m.generation.incrementAndGet()
                jobToCancel = m.launchJob
                m.launchJob = null
                reconcileToCancel = m.reconcileJob
                m.reconcileJob = null
                processToStop = m.process
                m.process = null
                m.state = ServerState.Idle
                publishStatesLocked()
            } else {
                jobToCancel = null
                reconcileToCancel = null
                processToStop = null
            }
        }
        jobToCancel?.cancel()
        reconcileToCancel?.cancel()
        if (processToStop != null) {
            val pending = CoroutineScope(Dispatchers.IO).launch {
                processToStop.stop()
            }
            synchronized(stateLock) {
                managedInstances[instanceId]?.stopJob = pending
            }
        }
        return startInstance(instanceId)
    }

    fun stopAllInstances() {
        val processes = mutableListOf<ServerProcess>()
        val jobs = mutableListOf<Job>()
        synchronized(stateLock) {
            for (m in managedInstances.values) {
                m.generation.incrementAndGet()
                m.launchJob?.let { jobs.add(it) }
                m.launchJob = null
                m.reconcileJob?.let { jobs.add(it) }
                m.reconcileJob = null
                m.process?.let { processes.add(it) }
                m.process = null
                m.state = ServerState.Stopped
            }
            _serverState.value = ServerState.Stopped
            publishStatesLocked()
        }
        jobs.forEach { it.cancel() }
        if (processes.isNotEmpty()) {
            detachForegroundNotification()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    processes.forEach { it.stop() }
                } finally {
                    if (activeInstanceCount() == 0 && !isServiceDestroyed) {
                        serviceScope.launch {
                            if (activeInstanceCount() == 0 && !isServiceDestroyed) {
                                stopForegroundAndSelf()
                            }
                        }
                    }
                }
            }
        } else {
            stopForegroundAndSelf()
        }
    }

    suspend fun probeServerHealth(instanceId: String): Boolean = withContext(Dispatchers.IO) {
        val proc = synchronized(stateLock) { managedInstances[instanceId]?.process } ?: return@withContext false
        proc.isProcessAlive() && proc.probeCurrentHealth()
    }

    /**
     * Probes every instance marked [ServerState.Ready] against live child process liveness
     * and the HTTP health endpoint so "Running" never relies on stale flags.
     */
    suspend fun refreshRunningStates() {
        val readyCandidates = synchronized(stateLock) {
            managedInstances.entries
                .filter { it.value.state is ServerState.Ready }
                .map { Triple(it.key, it.value.generation.get(), it.value.process) }
        }
        if (readyCandidates.isEmpty()) return

        val deadIds = withContext(Dispatchers.IO) {
            readyCandidates.mapNotNull { (id, gen, proc) ->
                val alive = proc != null && proc.isProcessAlive() && proc.probeCurrentHealth()
                if (!alive) id to gen else null
            }
        }
        if (deadIds.isEmpty()) return

        var remainingActive: Int
        synchronized(stateLock) {
            for ((id, gen) in deadIds) {
                val m = managedInstances[id] ?: continue
                if (m.generation.get() == gen && m.state is ServerState.Ready) {
                    m.process = null
                    m.state = ServerState.Stopped
                }
            }
            publishStatesLocked()
            remainingActive = managedInstances.values.count { it.state.isActive() }
        }
        if (remainingActive == 0) {
            stopForegroundAndSelf()
        } else {
            startForegroundServiceMinimal()
        }
    }

    fun getLogTail(instanceId: String, maxLines: Int = 30): String {
        val proc = synchronized(stateLock) { managedInstances[instanceId]?.process }
        return proc?.getLogTail(maxLines) ?: ""
    }

    private fun updateInstanceState(instanceId: String, expectedGen: Int, newState: ServerState) {
        var shouldStopForeground = false
        synchronized(stateLock) {
            val m = managedInstances[instanceId] ?: return
            if (m.generation.get() != expectedGen) return
            m.state = newState
            publishStatesLocked()
            if (newState is ServerState.Error || newState is ServerState.Stopped) {
                shouldStopForeground = managedInstances.values.none { it.state.isActive() }
            }
        }
        if (shouldStopForeground) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_DETACH)
            }
        } else {
            startForegroundServiceMinimal()
        }
    }

    private fun publishStatesLocked() {
        val snapshot = managedInstances.mapValues { it.value.state }
        _instanceStates.value = snapshot
        val firstActiveOrLatest = snapshot.values.firstOrNull { it.isActive() }
            ?: snapshot.values.lastOrNull()
            ?: ServerState.Stopped
        _serverState.value = firstActiveOrLatest
    }

    private fun detachForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun stopForegroundAndSelf() {
        detachForegroundNotification()
        stopSelf()
    }

    private fun startForegroundServiceMinimal() {
        val hubIntent = Intent(this, HubActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            hubIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val activeCount = activeInstanceCount()
        val contentText = if (activeCount > 1) {
            getString(R.string.server_service_notification_multi_desc, activeCount)
        } else {
            getString(R.string.server_service_notification_desc)
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.server_service_notification_title))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.server_service_notification_title),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.server_service_notification_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        super.onDestroy()
        unregisterDnsNetworkCallback()
        val processes = mutableListOf<ServerProcess>()
        val jobs = mutableListOf<Job>()
        synchronized(stateLock) {
            for (m in managedInstances.values) {
                m.generation.incrementAndGet()
                m.launchJob?.let { jobs.add(it) }
                m.reconcileJob?.let { jobs.add(it) }
                m.process?.let { processes.add(it) }
                m.state = ServerState.Stopped
            }
            _serverState.value = ServerState.Stopped
            _instanceStates.value = emptyMap()
        }
        jobs.forEach { it.cancel() }
        if (processes.isNotEmpty()) {
            CoroutineScope(Dispatchers.IO).launch {
                processes.forEach { it.stop() }
            }
        }
        serviceScope.cancel()
    }
}
