package com.example

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * ViewModel holding Instance Hub list state, live server status snapshots, dialogs,
 * tabbed New/Edit instance form state, and full-screen Open VSX Extensions Manager + Detail state.
 */
class HubViewModel @JvmOverloads constructor(
    private val openVsxClient: OpenVsxClient = OpenVsxClient(),
    private val searchDebounceMs: Long = 400L
) : ViewModel() {

    enum class EditorSection {
        GENERAL,
        ENVIRONMENT,
        PERFORMANCE,
        EXTENSIONS
    }

    enum class ExtensionsManagerTab {
        INSTALLED,
        BROWSE
    }

    data class MemoryPresets(
        val lowMb: Int,
        val defaultMb: Int,
        val highMb: Int
    )

    data class EditorUiState(
        val editingId: String? = null,
        val name: String = "",
        val startFolder: String = "",
        val activeFolder: ActiveFolder? = null,
        val settingsJson: String = "",
        val envVarsText: String = "",
        val nodeMemoryMb: String = InstanceRecord.DEFAULT_NODE_MEMORY_MB.toString(),
        val trustWorkspaceAutomatically: Boolean = InstanceRecord.DEFAULT_TRUST_WORKSPACE_AUTOMATICALLY,
        val selectedExtensions: List<SelectedExtension> = emptyList(),
        val diskExtensions: List<ExtensionSyncManager.DiskInstalledExtension> = emptyList(),
        val deletedExtensionIds: List<String> = emptyList(),
        val pendingEnablementOverrides: Map<String, Boolean> = emptyMap(),
        val defaultMemoryMb: Int = InstanceRecord.DEFAULT_NODE_MEMORY_MB,
        val maxAllowedMemoryMb: Int = 4096,
        val existingPort: Int = 0,
        val existingLastActiveAt: Long = 0L,
        val usesLegacyPaths: Boolean = false,
        val selectedSection: EditorSection = EditorSection.GENERAL,
        val initialName: String = "",
        val initialStartFolder: String = "",
        val initialSettingsJson: String = "",
        val initialEnvVarsText: String = "",
        val initialNodeMemoryMb: String = InstanceRecord.DEFAULT_NODE_MEMORY_MB.toString(),
        val initialTrustWorkspaceAutomatically: Boolean = InstanceRecord.DEFAULT_TRUST_WORKSPACE_AUTOMATICALLY,
        val initialManifestSignature: List<Triple<String, String, Boolean>> = emptyList(),
        val initialDeletedExtensionIds: List<String> = emptyList(),
        val nameError: String? = null,
        val startFolderError: String? = null,
        val settingsJsonError: String? = null,
        val envVarsError: String? = null,
        val nodeMemoryError: String? = null,
        val extensionSearchQuery: String = "",
        val extensionSearchResults: List<OpenVsxSearchResult> = emptyList(),
        val browseOffset: Int = 0,
        val browseTotalSize: Int = 0,
        val isSearchingExtensions: Boolean = false,
        val isLoadingMoreBrowse: Boolean = false,
        val extensionSearchUnavailable: Boolean = false,
        val browseErrorMessage: String? = null,
        val browseIsOffline: Boolean = false,
        val browseIsRateLimited: Boolean = false,
        val extensionManualError: String? = null,
        val isExtensionsManagerOpen: Boolean = false,
        val extensionsManagerTab: ExtensionsManagerTab = ExtensionsManagerTab.INSTALLED,
        val detailExtensionId: String? = null,
        val detailDiskExtension: ExtensionSyncManager.DiskInstalledExtension? = null,
        val detailMetadata: OpenVsxSearchResult? = null,
        val detailReadmeText: String? = null,
        val isDetailLoading: Boolean = false,
        val detailErrorMessage: String? = null,
        val isCheckingUpdate: Boolean = false,
        val detailUpdateChecked: Boolean = false,
        val detailUpdateResult: OpenVsxSearchResult? = null,
        val detailUpdateError: String? = null,
        val pendingDeleteExtension: SelectedExtension? = null,
        val reinstallCandidates: Map<String, OpenVsxSearchResult> = emptyMap(),
        val reinstallingExtensionIds: Set<String> = emptySet(),
        val reinstallErrors: Map<String, String> = emptyMap(),
        val suppressedReinstallKeys: Set<String> = emptySet()
    ) {
        fun computeMemoryPresets(): MemoryPresets {
            val min = InstanceRecord.MIN_NODE_MEMORY_MB
            val cap = maxAllowedMemoryMb.coerceAtLeast(min)
            val defVal = defaultMemoryMb.coerceIn(min, cap)
            val lowVal = 256.coerceIn(min, minOf(defVal, cap))
            val highVal = maxOf(defVal, minOf(2048, cap)).coerceIn(min, cap)
            return MemoryPresets(lowMb = lowVal, defaultMb = defVal, highMb = highVal)
        }

        fun currentManifestSignature(): List<Triple<String, String, Boolean>> =
            selectedExtensions
                .filter { it.inDesiredSet || it.isInstalled }
                .map {
                    Triple(
                        ExtensionSyncManager.baseIdLower(it.id),
                        it.version.trim(),
                        it.enabled
                    )
                }

        fun hasUnsavedChanges(): Boolean =
            name != initialName ||
                startFolder != initialStartFolder ||
                settingsJson != initialSettingsJson ||
                envVarsText != initialEnvVarsText ||
                nodeMemoryMb != initialNodeMemoryMb ||
                trustWorkspaceAutomatically != initialTrustWorkspaceAutomatically ||
                deletedExtensionIds != initialDeletedExtensionIds ||
                selectedExtensions.any { it.forceReinstall } ||
                currentManifestSignature() != initialManifestSignature

        fun hasTrustOrExtensionChanges(): Boolean =
            trustWorkspaceAutomatically != initialTrustWorkspaceAutomatically ||
                settingsJson != initialSettingsJson ||
                deletedExtensionIds != initialDeletedExtensionIds ||
                selectedExtensions.any { it.forceReinstall } ||
                currentManifestSignature() != initialManifestSignature

        fun extensionsCountAndSizeSummary(): String {
            val count = selectedExtensions.size
            if (count == 0) return "0 extensions"
            val diskByLower = diskExtensions.associateBy { ExtensionSyncManager.baseIdLower(it.id) }
            var totalBytes = 0L
            for (ext in selectedExtensions) {
                val disk = diskByLower[ExtensionSyncManager.baseIdLower(ext.id)]
                val bytes = disk?.sizeBytes ?: ext.sizeBytes ?: 0L
                if (bytes > 0L) totalBytes += bytes
            }
            val countLabel = "$count installed"
            return if (totalBytes > 0L) {
                "$countLabel, ${OpenVsxClient.formatSize(totalBytes)}"
            } else {
                countLabel
            }
        }
    }

    private val _instances = MutableStateFlow<List<InstanceRecord>>(emptyList())
    val instances: StateFlow<List<InstanceRecord>> = _instances.asStateFlow()

    private val _instanceStates = MutableStateFlow<Map<String, ServerService.ServerState>>(emptyMap())
    val instanceStates: StateFlow<Map<String, ServerService.ServerState>> = _instanceStates.asStateFlow()

    private val _editorState = MutableStateFlow<EditorUiState?>(null)
    val editorState: StateFlow<EditorUiState?> = _editorState.asStateFlow()

    private val _deleteConfirmTarget = MutableStateFlow<InstanceRecord?>(null)
    val deleteConfirmTarget: StateFlow<InstanceRecord?> = _deleteConfirmTarget.asStateFlow()

    private val _showLimitDialog = MutableStateFlow(false)
    val showLimitDialog: StateFlow<Boolean> = _showLimitDialog.asStateFlow()

    private val _showDiscardDialog = MutableStateFlow(false)
    val showDiscardDialog: StateFlow<Boolean> = _showDiscardDialog.asStateFlow()

    private var reloadJob: Job? = null
    private var syncScanJob: Job? = null
    private var syncDebounceJob: Job? = null
    private var syncGeneration: Long = 0L
    private var searchJob: Job? = null
    private var loadMoreJob: Job? = null
    private var detailJob: Job? = null
    private var updateCheckJob: Job? = null
    private var searchGeneration: Long = 0L
    private val metadataJobs = mutableMapOf<String, Job>()
    private val reinstallProbeJobs = mutableMapOf<String, Job>()
    private val reinstallJobs = mutableMapOf<String, Job>()
    private var syncHandle: ExtensionSyncManager.SyncHandle? = null
    private val dismissedInstalledLowerIds = mutableSetOf<String>()

    fun reloadInstances(context: Context) {
        _instances.value = InstanceStore.loadAll(context)
    }

    fun reloadInstancesAsync(context: Context, onLoaded: ((Long) -> Unit)? = null) {
        val appContext = context.applicationContext
        val startMs = android.os.SystemClock.elapsedRealtime()
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                InstanceStore.loadAll(appContext)
            }
            _instances.value = loaded
            onLoaded?.invoke(android.os.SystemClock.elapsedRealtime() - startMs)
        }
    }

    fun updateServiceStates(states: Map<String, ServerService.ServerState>) {
        _instanceStates.value = states
    }

    fun openCreateEditor(context: Context) {
        stopExtensionBackgroundTasks()
        val (defaultMb, maxMb) = InstanceRecord.getDeviceRamBoundsMb(context)
        val defaultText = defaultMb.toString()
        _showDiscardDialog.value = false
        _editorState.value = EditorUiState(
            nodeMemoryMb = defaultText,
            defaultMemoryMb = defaultMb,
            maxAllowedMemoryMb = maxMb,
            initialNodeMemoryMb = defaultText,
            selectedSection = EditorSection.GENERAL
        )
    }

    fun openEditEditor(context: Context, record: InstanceRecord) {
        stopExtensionBackgroundTasks()
        val (defaultMb, maxMb) = InstanceRecord.getDeviceRamBoundsMb(context)
        val initialFolder = record.startFolder.orEmpty()
        val initialJson = record.settingsJson.orEmpty()
        val initialEnv = InstanceRecord.formatEnvVars(record.envVars)
        val initialMem = record.nodeMemoryMb.toString()
        val manifest = record.effectiveManifest()
        val initialSelected = manifest.map { entry ->
            SelectedExtension(
                id = if (entry.version.isNotBlank()) "${entry.id}@${entry.version}" else entry.id,
                name = entry.name.ifBlank { entry.id },
                sizeBytes = entry.sizeBytes,
                isInstalled = false,
                inDesiredSet = true,
                version = entry.version,
                enabled = entry.enabled,
                targetPlatform = entry.targetPlatform,
                forceReinstall = entry.forceReinstall
            )
        }
        val signature = initialSelected.map {
            Triple(ExtensionSyncManager.baseIdLower(it.id), it.version.trim(), it.enabled)
        }

        _showDiscardDialog.value = false
        _editorState.value = EditorUiState(
            editingId = record.id,
            name = record.name,
            startFolder = initialFolder,
            activeFolder = record.activeFolder,
            settingsJson = initialJson,
            envVarsText = initialEnv,
            nodeMemoryMb = initialMem,
            trustWorkspaceAutomatically = record.trustWorkspaceAutomatically,
            selectedExtensions = initialSelected,
            deletedExtensionIds = record.deletedExtensionIds,
            pendingEnablementOverrides = record.pendingEnablementOverrides,
            defaultMemoryMb = defaultMb,
            maxAllowedMemoryMb = maxMb,
            existingPort = record.effectiveStablePort(),
            existingLastActiveAt = record.lastActiveAt,
            usesLegacyPaths = record.usesLegacyPaths,
            selectedSection = EditorSection.GENERAL,
            initialName = record.name,
            initialStartFolder = initialFolder,
            initialSettingsJson = initialJson,
            initialEnvVarsText = initialEnv,
            initialNodeMemoryMb = initialMem,
            initialTrustWorkspaceAutomatically = record.trustWorkspaceAutomatically,
            initialManifestSignature = signature,
            initialDeletedExtensionIds = record.deletedExtensionIds
        )

        handleSync(context, record)
        hydrateMetadataForExtensions(_editorState.value?.selectedExtensions.orEmpty())
    }

    fun refreshDiskExtensions(context: Context) {
        val current = _editorState.value ?: return
        val editId = current.editingId ?: return
        val appContext = context.applicationContext
        val gen = ++syncGeneration
        syncScanJob?.cancel()
        syncScanJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val record = InstanceStore.findById(appContext, editId) ?: return@withContext null
                val paths = try {
                    InstanceStore.resolvePaths(appContext, record)
                } catch (_: Exception) {
                    return@withContext null
                }
                val disk = ExtensionSyncManager.scanExtensionsFolder(paths.extensionsDir)
                val ipcInstalled = ExtensionSyncManager.readInstalledExtensions(
                    ipcDir = paths.ipcDir,
                    extensionsDir = paths.extensionsDir,
                    preScannedDisk = disk
                )
                disk to ipcInstalled
            } ?: return@launch
            if (!isActive || gen != syncGeneration) return@launch
            applyDiskAndIpcSnapshot(editId, result.first, result.second)
        }
    }

    /**
     * Real event-driven sync for existing instances using [ExtensionSyncManager.handleSync] +
     * direct `--extensions-dir` folder scanning, executed asynchronously off the main thread
     * with debounced FileObserver callbacks so Configure opens without blocking the UI thread.
     */
    fun handleSync(context: Context, record: InstanceRecord) {
        syncHandle?.stop()
        syncHandle = null
        syncDebounceJob?.cancel()
        syncDebounceJob = null
        syncScanJob?.cancel()
        val appContext = context.applicationContext
        val targetEditingId = record.id
        val gen = ++syncGeneration

        syncScanJob = viewModelScope.launch {
            val initialSnapshot = withContext(Dispatchers.IO) {
                val paths = try {
                    InstanceStore.resolvePaths(appContext, record)
                } catch (_: Exception) {
                    return@withContext null
                }
                val disk = ExtensionSyncManager.scanExtensionsFolder(paths.extensionsDir)
                val installed = ExtensionSyncManager.readInstalledExtensions(
                    ipcDir = paths.ipcDir,
                    extensionsDir = paths.extensionsDir,
                    preScannedDisk = disk
                )
                val handle = ExtensionSyncManager.watchDirectories(
                    ipcDir = paths.ipcDir,
                    extensionsDir = paths.extensionsDir
                ) {
                    syncDebounceJob?.cancel()
                    syncDebounceJob = viewModelScope.launch {
                        delay(250L)
                        if (gen != syncGeneration) return@launch
                        val refreshed = withContext(Dispatchers.IO) {
                            val updatedDisk = ExtensionSyncManager.scanExtensionsFolder(paths.extensionsDir)
                            val updatedInstalled = ExtensionSyncManager.readInstalledExtensions(
                                ipcDir = paths.ipcDir,
                                extensionsDir = paths.extensionsDir,
                                preScannedDisk = updatedDisk
                            )
                            updatedDisk to updatedInstalled
                        }
                        if (!isActive || gen != syncGeneration) return@launch
                        applyDiskAndIpcSnapshot(targetEditingId, refreshed.first, refreshed.second)
                    }
                }
                Triple(disk, installed, handle)
            } ?: return@launch

            if (!isActive || gen != syncGeneration || _editorState.value?.editingId != targetEditingId) {
                initialSnapshot.third.stop()
                return@launch
            }
            syncHandle?.stop()
            syncHandle = initialSnapshot.third
            applyDiskAndIpcSnapshot(targetEditingId, initialSnapshot.first, initialSnapshot.second)
        }
    }

    internal fun applyInstalledSyncSnapshot(
        editingId: String,
        installed: List<ExtensionSyncManager.InstalledExtensionInfo>
    ) {
        val current = _editorState.value ?: return
        applyDiskAndIpcSnapshot(editingId, current.diskExtensions, installed)
    }

    internal fun applyDiskAndIpcSnapshot(
        editingId: String,
        disk: List<ExtensionSyncManager.DiskInstalledExtension>,
        installed: List<ExtensionSyncManager.InstalledExtensionInfo>
    ) {
        val current = _editorState.value ?: return
        if (current.editingId != editingId) return

        val deletedSet = current.deletedExtensionIds
            .map { ExtensionSyncManager.baseIdLower(it) }
            .toSet()

        val combinedInstalled = buildList {
            val seen = mutableSetOf<String>()
            for (d in disk) {
                val k = ExtensionSyncManager.baseIdLower(d.id)
                if (k !in deletedSet && seen.add(k)) {
                    add(ExtensionSyncManager.InstalledExtensionInfo(d.id, d.displayName, d.version))
                }
            }
            for (i in installed) {
                val k = ExtensionSyncManager.baseIdLower(i.id)
                if (k !in deletedSet && seen.add(k)) {
                    add(i)
                }
            }
        }

        val installedBaseKeys = combinedInstalled.map { ExtensionSyncManager.baseIdLower(it.id) }.toSet()
        dismissedInstalledLowerIds.retainAll(installedBaseKeys)

        val diskByLower = disk.associateBy { ExtensionSyncManager.baseIdLower(it.id) }
        val mergedRaw = ExtensionSyncManager.mergeExtensions(
            current = current.selectedExtensions,
            installed = combinedInstalled,
            dismissedInstalledLowerIds = dismissedInstalledLowerIds + deletedSet
        )
        val merged = mergedRaw.map { ext ->
            val key = ExtensionSyncManager.baseIdLower(ext.id)
            val diskMatch = diskByLower[key]
            val overrideEnabled = current.pendingEnablementOverrides[key]
            val isActivelyReinstalling = key in current.reinstallingExtensionIds
            val diskHasUnsupportedIssue = diskMatch == null ||
                diskMatch.compatibility?.hasUnsupportedNativeBinary == true ||
                OpenVsxClient.isUnsupportedTargetPlatform(diskMatch.targetPlatform)
            val expectedTp = OpenVsxClient.normalizeTargetPlatform(ext.targetPlatform)
            val actualTp = diskMatch?.let { OpenVsxClient.normalizeTargetPlatform(it.targetPlatform) }
            val matchesTargetBuildOnDisk = diskMatch != null &&
                !diskHasUnsupportedIssue &&
                (ext.version.isBlank() || diskMatch.version.equals(ext.version, ignoreCase = true)) &&
                (expectedTp == null || actualTp == null || expectedTp == actualTp)
            val preserveQueuedReinstall = ext.forceReinstall &&
                (isActivelyReinstalling || !matchesTargetBuildOnDisk)
            ext.copy(
                name = if (diskMatch != null && (ext.name == ext.id || ext.name.isBlank())) diskMatch.displayName else ext.name,
                version = ext.version.ifBlank { diskMatch?.version.orEmpty() },
                sizeBytes = diskMatch?.sizeBytes ?: ext.sizeBytes,
                isInstalled = if (preserveQueuedReinstall || isActivelyReinstalling) false else ext.isInstalled,
                enabled = overrideEnabled ?: ext.enabled,
                targetPlatform = if (matchesTargetBuildOnDisk) {
                    actualTp ?: ext.targetPlatform
                } else {
                    ext.targetPlatform ?: diskMatch?.targetPlatform
                },
                forceReinstall = preserveQueuedReinstall
            )
        }
        val activeDetailDisk = current.detailExtensionId?.let { detId ->
            diskByLower[ExtensionSyncManager.baseIdLower(detId)]
        }
        val compatibleDiskKeys = disk.filter { d ->
            d.compatibility?.hasUnsupportedNativeBinary != true &&
                !OpenVsxClient.isUnsupportedTargetPlatform(d.targetPlatform)
        }.map { ExtensionSyncManager.baseIdLower(it.id) }.toSet()
        val nextReinstallCandidates = current.reinstallCandidates.filterKeys { it !in compatibleDiskKeys }

        // Keep initial snapshot in sync when auto-discovering disk extensions before any user edits
        val mergedSignature = merged
            .filter { it.inDesiredSet || it.isInstalled }
            .map { Triple(ExtensionSyncManager.baseIdLower(it.id), it.version.trim(), it.enabled) }
        val nextInitialSig = if (!current.hasUnsavedChanges()) {
            mergedSignature
        } else {
            current.initialManifestSignature
        }

        _editorState.value = current.copy(
            selectedExtensions = merged,
            diskExtensions = disk,
            detailDiskExtension = if (current.detailExtensionId != null) {
                activeDetailDisk ?: current.detailDiskExtension
            } else {
                null
            },
            initialManifestSignature = nextInitialSig,
            reinstallCandidates = nextReinstallCandidates
        )
        hydrateMetadataForExtensions(merged.filter { it.sizeBytes == null })
        probeReinstallCandidatesForDisk(disk)
    }

    fun selectSection(section: EditorSection) {
        val current = _editorState.value ?: return
        if (current.selectedSection == section) return
        _editorState.value = current.copy(selectedSection = section)
    }

    fun onNameChanged(value: String) {
        _editorState.value = _editorState.value?.copy(name = value, nameError = null)
    }

    fun onStartFolderChanged(value: String) {
        _editorState.value = _editorState.value?.copy(startFolder = value, startFolderError = null)
    }

    fun onSettingsJsonChanged(value: String) {
        _editorState.value = _editorState.value?.copy(settingsJson = value, settingsJsonError = null)
    }

    fun onEnvVarsChanged(value: String) {
        _editorState.value = _editorState.value?.copy(envVarsText = value, envVarsError = null)
    }

    fun onTrustWorkspaceAutomaticallyChanged(enabled: Boolean) {
        _editorState.value = _editorState.value?.copy(trustWorkspaceAutomatically = enabled)
    }

    fun onNodeMemoryChanged(value: String) {
        val numericOnly = value.filter { it.isDigit() }
        _editorState.value = _editorState.value?.copy(nodeMemoryMb = numericOnly, nodeMemoryError = null)
    }

    fun onNodeMemorySliderChanged(mb: Int) {
        val current = _editorState.value ?: return
        val clamped = mb.coerceIn(
            InstanceRecord.MIN_NODE_MEMORY_MB,
            current.maxAllowedMemoryMb.coerceAtLeast(InstanceRecord.MIN_NODE_MEMORY_MB)
        )
        _editorState.value = current.copy(
            nodeMemoryMb = clamped.toString(),
            nodeMemoryError = null
        )
    }

    fun openExtensionsManager(context: Context? = null, initialTab: ExtensionsManagerTab = ExtensionsManagerTab.INSTALLED) {
        val current = _editorState.value ?: return
        _editorState.value = current.copy(
            isExtensionsManagerOpen = true,
            extensionsManagerTab = initialTab,
            detailExtensionId = null
        )
        if (context != null) {
            refreshDiskExtensions(context)
        }
    }

    fun closeExtensionsManager() {
        val current = _editorState.value ?: return
        detailJob?.cancel()
        updateCheckJob?.cancel()
        _editorState.value = current.copy(
            isExtensionsManagerOpen = false,
            detailExtensionId = null,
            pendingDeleteExtension = null
        )
    }

    fun selectExtensionsManagerTab(tab: ExtensionsManagerTab) {
        val current = _editorState.value ?: return
        _editorState.value = current.copy(extensionsManagerTab = tab)
    }

    fun onExtensionSearchQueryChanged(query: String) {
        searchJob?.cancel()
        loadMoreJob?.cancel()
        val gen = ++searchGeneration
        val current = _editorState.value ?: return
        val trimmed = query.trim()

        if (trimmed.isEmpty()) {
            _editorState.value = current.copy(
                extensionSearchQuery = query,
                extensionSearchResults = emptyList(),
                browseOffset = 0,
                browseTotalSize = 0,
                isSearchingExtensions = false,
                isLoadingMoreBrowse = false,
                extensionSearchUnavailable = false,
                browseErrorMessage = null,
                browseIsOffline = false,
                browseIsRateLimited = false,
                extensionManualError = null
            )
            return
        }

        _editorState.value = current.copy(
            extensionSearchQuery = query,
            isSearchingExtensions = true,
            isLoadingMoreBrowse = false,
            extensionSearchUnavailable = false,
            browseErrorMessage = null,
            browseIsOffline = false,
            browseIsRateLimited = false,
            extensionManualError = null
        )

        searchJob = viewModelScope.launch {
            if (searchDebounceMs > 0L) {
                delay(searchDebounceMs)
            }
            val result = openVsxClient.searchPage(
                query = trimmed,
                size = OpenVsxClient.BROWSE_PAGE_SIZE,
                offset = 0
            )
            if (!isActive || gen != searchGeneration) return@launch
            val latest = _editorState.value ?: return@launch
            if (gen != searchGeneration) return@launch

            result.fold(
                onSuccess = { page ->
                    _editorState.value = latest.copy(
                        extensionSearchResults = page.results,
                        browseOffset = page.results.size,
                        browseTotalSize = page.totalSize,
                        isSearchingExtensions = false,
                        extensionSearchUnavailable = false,
                        browseErrorMessage = null,
                        browseIsOffline = false,
                        browseIsRateLimited = false
                    )
                },
                onFailure = { err ->
                    val ovx = err as? OpenVsxException
                    _editorState.value = latest.copy(
                        extensionSearchResults = emptyList(),
                        browseOffset = 0,
                        browseTotalSize = 0,
                        isSearchingExtensions = false,
                        extensionSearchUnavailable = true,
                        browseErrorMessage = err.message ?: "Search failed. Check your connection.",
                        browseIsOffline = ovx?.isOffline == true,
                        browseIsRateLimited = ovx?.isRateLimited == true
                    )
                }
            )
        }
    }

    fun retryBrowseSearch() {
        val current = _editorState.value ?: return
        onExtensionSearchQueryChanged(current.extensionSearchQuery)
    }

    fun loadNextBrowsePage() {
        val current = _editorState.value ?: return
        val trimmed = current.extensionSearchQuery.trim()
        if (trimmed.isEmpty() ||
            current.isSearchingExtensions ||
            current.isLoadingMoreBrowse ||
            current.extensionSearchResults.size >= current.browseTotalSize
        ) {
            return
        }
        val gen = searchGeneration
        val nextOffset = current.extensionSearchResults.size
        _editorState.value = current.copy(isLoadingMoreBrowse = true, browseErrorMessage = null)

        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            val result = openVsxClient.searchPage(
                query = trimmed,
                size = OpenVsxClient.BROWSE_PAGE_SIZE,
                offset = nextOffset
            )
            if (!isActive || gen != searchGeneration) return@launch
            val latest = _editorState.value ?: return@launch
            if (gen != searchGeneration) return@launch

            result.fold(
                onSuccess = { page ->
                    val existingKeys = latest.extensionSearchResults
                        .map { ExtensionSyncManager.baseIdLower(it.id) }
                        .toMutableSet()
                    val combined = latest.extensionSearchResults.toMutableList()
                    for (item in page.results) {
                        if (existingKeys.add(ExtensionSyncManager.baseIdLower(item.id))) {
                            combined.add(item)
                        }
                    }
                    _editorState.value = latest.copy(
                        extensionSearchResults = combined,
                        browseOffset = nextOffset + page.results.size,
                        browseTotalSize = maxOf(latest.browseTotalSize, page.totalSize),
                        isLoadingMoreBrowse = false,
                        browseErrorMessage = null
                    )
                },
                onFailure = { err ->
                    val ovx = err as? OpenVsxException
                    _editorState.value = latest.copy(
                        isLoadingMoreBrowse = false,
                        browseErrorMessage = err.message ?: "Failed to load more results.",
                        browseIsOffline = ovx?.isOffline == true,
                        browseIsRateLimited = ovx?.isRateLimited == true
                    )
                }
            )
        }
    }

    fun onAddSearchResult(item: OpenVsxSearchResult) {
        val current = _editorState.value ?: return
        val key = ExtensionSyncManager.baseIdLower(item.id)
        dismissedInstalledLowerIds.remove(key)

        val existingIdx = current.selectedExtensions.indexOfFirst {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }
        val updatedList = current.selectedExtensions.toMutableList()
        if (existingIdx >= 0) {
            val prev = updatedList[existingIdx]
            updatedList[existingIdx] = prev.copy(
                name = item.displayName.ifBlank { prev.name },
                version = item.version.ifBlank { prev.version },
                sizeBytes = item.sizeBytes ?: prev.sizeBytes,
                inDesiredSet = true,
                enabled = true,
                targetPlatform = item.targetPlatform ?: prev.targetPlatform,
                forceReinstall = false
            )
        } else {
            updatedList.add(
                SelectedExtension(
                    id = item.id,
                    name = item.displayName.ifBlank { item.id },
                    sizeBytes = item.sizeBytes,
                    isInstalled = false,
                    inDesiredSet = true,
                    version = item.version,
                    enabled = true,
                    targetPlatform = item.targetPlatform
                )
            )
        }

        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            deletedExtensionIds = current.deletedExtensionIds.filterNot {
                ExtensionSyncManager.baseIdLower(it) == key
            },
            pendingEnablementOverrides = current.pendingEnablementOverrides + (key to true),
            extensionManualError = null
        )

        if (item.sizeBytes == null) {
            resolveItemSizeInBackground(item.id, item.version, item.downloadUrl)
        }
    }

    fun reinstallCompatibleExtension(extensionId: String) {
        reinstallCompatibleExtension(extensionId, null)
    }

    fun reinstallCompatibleExtension(extensionId: String, context: Context?) {
        val current = _editorState.value ?: return
        val key = ExtensionSyncManager.baseIdLower(extensionId)
        val candidate = current.reinstallCandidates[key] ?: return
        if (key in current.reinstallingExtensionIds) return
        val existingIdx = current.selectedExtensions.indexOfFirst {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }
        val preservedEnabled = if (existingIdx >= 0) {
            current.selectedExtensions[existingIdx].enabled
        } else {
            true
        }
        val candidateVersion = candidate.version.trim()
        val fullId = if (candidateVersion.isNotBlank()) "${candidate.id}@$candidateVersion" else candidate.id
        val editId = current.editingId

        if (context == null || editId == null) {
            val updatedList = current.selectedExtensions.toMutableList()
            if (existingIdx >= 0) {
                val prev = updatedList[existingIdx]
                updatedList[existingIdx] = prev.copy(
                    id = fullId,
                    name = candidate.displayName.ifBlank { prev.name },
                    version = candidateVersion,
                    sizeBytes = candidate.sizeBytes ?: prev.sizeBytes,
                    isInstalled = false,
                    inDesiredSet = true,
                    enabled = preservedEnabled,
                    targetPlatform = candidate.targetPlatform,
                    forceReinstall = true
                )
            } else {
                updatedList.add(
                    SelectedExtension(
                        id = fullId,
                        name = candidate.displayName.ifBlank { candidate.id },
                        sizeBytes = candidate.sizeBytes,
                        isInstalled = false,
                        inDesiredSet = true,
                        version = candidateVersion,
                        enabled = preservedEnabled,
                        targetPlatform = candidate.targetPlatform,
                        forceReinstall = true
                    )
                )
            }
            _editorState.value = current.copy(
                selectedExtensions = updatedList,
                deletedExtensionIds = current.deletedExtensionIds.filterNot {
                    ExtensionSyncManager.baseIdLower(it) == key
                },
                pendingEnablementOverrides = current.pendingEnablementOverrides + (key to preservedEnabled)
            )
            return
        }

        val appContext = context.applicationContext
        val updatedList = current.selectedExtensions.toMutableList()
        if (existingIdx >= 0) {
            val prev = updatedList[existingIdx]
            updatedList[existingIdx] = prev.copy(
                id = fullId,
                name = candidate.displayName.ifBlank { prev.name },
                version = candidateVersion,
                sizeBytes = candidate.sizeBytes ?: prev.sizeBytes,
                isInstalled = false,
                inDesiredSet = true,
                enabled = preservedEnabled,
                targetPlatform = candidate.targetPlatform,
                forceReinstall = true
            )
        } else {
            updatedList.add(
                SelectedExtension(
                    id = fullId,
                    name = candidate.displayName.ifBlank { candidate.id },
                    sizeBytes = candidate.sizeBytes,
                    isInstalled = false,
                    inDesiredSet = true,
                    version = candidateVersion,
                    enabled = preservedEnabled,
                    targetPlatform = candidate.targetPlatform,
                    forceReinstall = true
                )
            )
        }
        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            deletedExtensionIds = current.deletedExtensionIds.filterNot {
                ExtensionSyncManager.baseIdLower(it) == key
            },
            pendingEnablementOverrides = current.pendingEnablementOverrides + (key to preservedEnabled),
            reinstallingExtensionIds = current.reinstallingExtensionIds + key,
            reinstallErrors = current.reinstallErrors - key
        )

        reinstallJobs[key]?.cancel()
        reinstallJobs[key] = viewModelScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val record = InstanceStore.findById(appContext, editId)
                        ?: throw IllegalStateException("Instance not found.")
                    val paths = InstanceStore.resolvePaths(appContext, record)
                    paths.extensionsDir.mkdirs()
                    paths.tmpDir.mkdirs()

                    val resolvedMeta = if (!candidate.downloadUrl.isNullOrBlank()) {
                        candidate
                    } else {
                        val ns = candidate.namespace.ifBlank { candidate.id.substringBefore('.') }
                        val nm = candidate.name.ifBlank { candidate.id.substringAfter('.', "") }
                        openVsxClient.fetchDetail(
                            namespace = ns,
                            name = nm,
                            version = candidateVersion.ifBlank { null },
                            allowUnsupportedFallback = false
                        ).getOrThrow()
                            ?: throw OpenVsxException("Compatible build metadata unavailable for ${candidate.id}")
                    }
                    val downloadUrl = resolvedMeta.downloadUrl?.takeIf { it.isNotBlank() }
                        ?: throw OpenVsxException("Download URL missing for ${resolvedMeta.id}")

                    val tempVsix = File(
                        paths.tmpDir,
                        "reinstall-${key.replace('.', '_')}-${UUID.randomUUID()}.vsix"
                    )
                    val installed = try {
                        openVsxClient.downloadVsix(downloadUrl, tempVsix).getOrThrow()
                        ExtensionInstaller.installVsixFromFile(
                            vsixFile = tempVsix,
                            extensionsDir = paths.extensionsDir,
                            fallbackId = resolvedMeta.id,
                            fallbackVersion = resolvedMeta.version,
                            targetPlatform = resolvedMeta.targetPlatform
                        )
                    } finally {
                        tempVsix.delete()
                    }

                    val existingManifest = record.effectiveManifest().toMutableList()
                    val manifestIdx = existingManifest.indexOfFirst { it.baseIdLower() == key }
                    val prevEntry = if (manifestIdx >= 0) existingManifest[manifestIdx] else null
                    val nextEntry = ManagedExtension(
                        id = installed.id,
                        version = installed.version,
                        enabled = preservedEnabled,
                        name = resolvedMeta.displayName.ifBlank { prevEntry?.name ?: installed.id },
                        sizeBytes = installed.sizeBytes,
                        downloadUrl = resolvedMeta.downloadUrl,
                        iconUrl = resolvedMeta.iconUrl ?: prevEntry?.iconUrl,
                        targetPlatform = installed.targetPlatform,
                        forceReinstall = false
                    )
                    if (manifestIdx >= 0) {
                        existingManifest[manifestIdx] = nextEntry
                    } else {
                        existingManifest.add(nextEntry)
                    }
                    val nextDeleted = record.deletedExtensionIds.filterNot {
                        ExtensionSyncManager.baseIdLower(it) == key
                    }
                    val nextPending = record.pendingEnablementOverrides + (key to preservedEnabled)
                    InstanceStore.updateExtensionState(
                        context = appContext,
                        id = editId,
                        manifest = existingManifest,
                        deletedExtensionIds = nextDeleted,
                        pendingEnablementOverrides = nextPending
                    )
                    val reloadedInstances = InstanceStore.loadAll(appContext)
                    val freshDisk = ExtensionSyncManager.scanExtensionsFolder(paths.extensionsDir)
                    val freshIpc = ExtensionSyncManager.readInstalledExtensions(
                        ipcDir = paths.ipcDir,
                        extensionsDir = paths.extensionsDir,
                        preScannedDisk = freshDisk
                    )
                    ReinstallOutcome(
                        resolvedMeta = resolvedMeta,
                        installed = installed,
                        reloadedInstances = reloadedInstances,
                        freshDisk = freshDisk,
                        freshIpc = freshIpc
                    )
                }

                _instances.value = outcome.reloadedInstances
                val latest = _editorState.value ?: return@launch
                if (latest.editingId != editId) return@launch

                val installed = outcome.installed
                val stillIncompatible = installed.compatibility.hasUnsupportedNativeBinary ||
                    OpenVsxClient.isUnsupportedTargetPlatform(installed.targetPlatform)
                val errorNote = if (stillIncompatible) {
                    val issue = installed.compatibility.primaryIssue
                    if (issue != null) {
                        "Installed v${installed.version} (${installed.targetPlatform}), but ${issue.relativePath} is still incompatible (${issue.reason ?: "unsupported native binary"})."
                    } else {
                        "Installed v${installed.version} (${installed.targetPlatform}), which is still unsupported on this device."
                    }
                } else {
                    null
                }

                val installedSpec = if (installed.version.isNotBlank()) {
                    "${installed.id}@${installed.version}"
                } else {
                    installed.id
                }
                val nextSelected = latest.selectedExtensions.map { ext ->
                    if (ExtensionSyncManager.baseIdLower(ext.id) == key) {
                        ext.copy(
                            id = installedSpec,
                            name = outcome.resolvedMeta.displayName.ifBlank { ext.name },
                            version = installed.version,
                            sizeBytes = installed.sizeBytes,
                            isInstalled = true,
                            inDesiredSet = true,
                            enabled = preservedEnabled,
                            targetPlatform = installed.targetPlatform,
                            forceReinstall = false
                        )
                    } else {
                        ext
                    }
                }
                val updatedSigEntry = Triple(key, installed.version.trim(), preservedEnabled)
                val nextInitialSig = if (latest.initialManifestSignature.any { it.first == key }) {
                    latest.initialManifestSignature.map { if (it.first == key) updatedSigEntry else it }
                } else {
                    latest.initialManifestSignature + updatedSigEntry
                }
                val isDetailTarget = latest.detailExtensionId != null &&
                    ExtensionSyncManager.baseIdLower(latest.detailExtensionId) == key

                _editorState.value = latest.copy(
                    selectedExtensions = nextSelected,
                    initialManifestSignature = nextInitialSig,
                    detailMetadata = if (isDetailTarget) outcome.resolvedMeta else latest.detailMetadata,
                    reinstallingExtensionIds = latest.reinstallingExtensionIds - key,
                    reinstallCandidates = latest.reinstallCandidates - key,
                    suppressedReinstallKeys = if (stillIncompatible) {
                        latest.suppressedReinstallKeys + key
                    } else {
                        latest.suppressedReinstallKeys - key
                    },
                    reinstallErrors = if (errorNote != null) {
                        latest.reinstallErrors + (key to errorNote)
                    } else {
                        latest.reinstallErrors - key
                    }
                )
                applyDiskAndIpcSnapshot(editId, outcome.freshDisk, outcome.freshIpc)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                val latest = _editorState.value ?: return@launch
                if (latest.editingId != editId) return@launch
                val diskMatch = latest.diskExtensions.firstOrNull {
                    ExtensionSyncManager.baseIdLower(it.id) == key
                }
                val reverted = latest.selectedExtensions.map { ext ->
                    if (ExtensionSyncManager.baseIdLower(ext.id) == key) {
                        ext.copy(
                            isInstalled = diskMatch != null,
                            forceReinstall = false,
                            version = diskMatch?.version?.ifBlank { ext.version } ?: ext.version,
                            targetPlatform = diskMatch?.targetPlatform ?: ext.targetPlatform
                        )
                    } else {
                        ext
                    }
                }
                _editorState.value = latest.copy(
                    selectedExtensions = reverted,
                    reinstallingExtensionIds = latest.reinstallingExtensionIds - key,
                    reinstallErrors = latest.reinstallErrors + (
                        key to (e.message ?: "Failed to reinstall compatible build.")
                    )
                )
            }
        }
    }

    private data class ReinstallOutcome(
        val resolvedMeta: OpenVsxSearchResult,
        val installed: ExtensionInstaller.InstalledVsixResult,
        val reloadedInstances: List<InstanceRecord>,
        val freshDisk: List<ExtensionSyncManager.DiskInstalledExtension>,
        val freshIpc: List<ExtensionSyncManager.InstalledExtensionInfo>
    )

    fun onAddManualExtension(): Boolean {
        val current = _editorState.value ?: return false
        val raw = current.extensionSearchQuery.trim()
        val validationError = OpenVsxClient.validateExtensionId(raw)
        if (validationError != null) {
            _editorState.value = current.copy(extensionManualError = validationError)
            return false
        }

        val key = ExtensionSyncManager.baseIdLower(raw)
        dismissedInstalledLowerIds.remove(key)
        val baseId = raw.substringBefore('@')
        val version = raw.substringAfter('@', "")

        val existingIdx = current.selectedExtensions.indexOfFirst {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }
        val updatedList = current.selectedExtensions.toMutableList()
        if (existingIdx >= 0) {
            val prev = updatedList[existingIdx]
            updatedList[existingIdx] = prev.copy(inDesiredSet = true, enabled = true)
        } else {
            updatedList.add(
                SelectedExtension(
                    id = raw,
                    name = baseId,
                    sizeBytes = null,
                    isInstalled = false,
                    inDesiredSet = true,
                    version = version,
                    enabled = true
                )
            )
        }

        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            deletedExtensionIds = current.deletedExtensionIds.filterNot {
                ExtensionSyncManager.baseIdLower(it) == key
            },
            pendingEnablementOverrides = current.pendingEnablementOverrides + (key to true),
            extensionSearchQuery = "",
            isSearchingExtensions = false,
            extensionManualError = null
        )
        hydrateMetadataForExtensions(listOfNotNull(updatedList.firstOrNull {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }))
        return true
    }

    fun onToggleExtensionEnabled(id: String, enabled: Boolean) {
        val current = _editorState.value ?: return
        val key = ExtensionSyncManager.baseIdLower(id)
        val updatedList = current.selectedExtensions.map { ext ->
            if (ExtensionSyncManager.baseIdLower(ext.id) == key) {
                ext.copy(enabled = enabled, inDesiredSet = true)
            } else {
                ext
            }
        }
        val nextPending = current.pendingEnablementOverrides.toMutableMap()
        nextPending[key] = enabled
        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            pendingEnablementOverrides = nextPending
        )
    }

    fun requestDeleteExtension(ext: SelectedExtension) {
        _editorState.value = _editorState.value?.copy(pendingDeleteExtension = ext)
    }

    fun dismissDeleteExtension() {
        _editorState.value = _editorState.value?.copy(pendingDeleteExtension = null)
    }

    fun confirmDeleteExtension() {
        val current = _editorState.value ?: return
        val target = current.pendingDeleteExtension ?: return
        onRemoveExtension(target.id)
    }

    fun onRemoveExtension(id: String) {
        val current = _editorState.value ?: return
        val key = ExtensionSyncManager.baseIdLower(id)
        val target = current.selectedExtensions.firstOrNull {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }
        if (target?.isInstalled == true) {
            dismissedInstalledLowerIds.add(key)
        }
        val updatedList = current.selectedExtensions.filterNot {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }
        val updatedDeleted = if ((target?.isInstalled == true) ||
            current.diskExtensions.any { ExtensionSyncManager.baseIdLower(it.id) == key }
        ) {
            (current.deletedExtensionIds + key).distinct()
        } else {
            current.deletedExtensionIds
        }
        val closeDetail = current.detailExtensionId?.let {
            ExtensionSyncManager.baseIdLower(it) == key
        } == true

        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            deletedExtensionIds = updatedDeleted,
            pendingEnablementOverrides = current.pendingEnablementOverrides.filterKeys { it != key },
            pendingDeleteExtension = null,
            detailExtensionId = if (closeDetail) null else current.detailExtensionId
        )
    }

    fun openExtensionDetail(extensionId: String) {
        val current = _editorState.value ?: return
        val baseLower = ExtensionSyncManager.baseIdLower(extensionId)
        val cleanBaseId = extensionId.trim().substringBefore('@')
        val diskMatch = current.diskExtensions.firstOrNull {
            ExtensionSyncManager.baseIdLower(it.id) == baseLower
        }
        val browseMatch = current.extensionSearchResults.firstOrNull {
            ExtensionSyncManager.baseIdLower(it.id) == baseLower
        }

        detailJob?.cancel()
        updateCheckJob?.cancel()
        _editorState.value = current.copy(
            detailExtensionId = cleanBaseId,
            detailDiskExtension = diskMatch,
            detailMetadata = browseMatch,
            detailReadmeText = null,
            isDetailLoading = true,
            detailErrorMessage = null,
            isCheckingUpdate = false,
            detailUpdateChecked = false,
            detailUpdateResult = null,
            detailUpdateError = null
        )

        val ns = cleanBaseId.substringBefore('.')
        val name = cleanBaseId.substringAfter('.', "")
        val localReadmeFile = diskMatch?.localReadmeFile

        detailJob = viewModelScope.launch {
            val localReadme = withContext(Dispatchers.IO) {
                localReadmeFile?.let { f ->
                    try {
                        if (f.exists() && f.isFile && f.length() <= 512L * 1024L) {
                            f.readText(Charsets.UTF_8)
                        } else if (f.exists() && f.isFile) {
                            f.bufferedReader(Charsets.UTF_8).use { reader ->
                                val buf = CharArray(512 * 1024)
                                val n = reader.read(buf)
                                if (n > 0) String(buf, 0, n) else null
                            }
                        } else {
                            null
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            if (!isActive || _editorState.value?.detailExtensionId != cleanBaseId) return@launch
            if (!localReadme.isNullOrBlank()) {
                _editorState.value = _editorState.value?.copy(detailReadmeText = localReadme)
            }

            if (ns.isBlank() || name.isBlank()) {
                _editorState.value = _editorState.value?.copy(isDetailLoading = false)
                return@launch
            }

            val detailResult = openVsxClient.fetchDetail(ns, name, null, allowUnsupportedFallback = true)
            if (!isActive || _editorState.value?.detailExtensionId != cleanBaseId) return@launch

            val meta = detailResult.getOrNull()
            val detailErr = detailResult.exceptionOrNull()?.message
            var readme = localReadme
            if (meta?.readmeUrl != null) {
                val remoteReadme = openVsxClient.fetchReadme(meta.readmeUrl).getOrNull()
                if (!remoteReadme.isNullOrBlank()) {
                    readme = remoteReadme
                }
            }
            if (!isActive || _editorState.value?.detailExtensionId != cleanBaseId) return@launch

            val latest = _editorState.value ?: return@launch
            _editorState.value = latest.copy(
                detailMetadata = meta ?: latest.detailMetadata,
                detailReadmeText = readme ?: latest.detailReadmeText,
                isDetailLoading = false,
                detailErrorMessage = if (meta == null && latest.detailDiskExtension == null) detailErr else null
            )
            if (diskMatch != null) {
                probeReinstallCandidatesForDisk(listOf(diskMatch))
            }
        }
    }

    fun retryExtensionDetail() {
        val extId = _editorState.value?.detailExtensionId ?: return
        openExtensionDetail(extId)
    }

    fun closeExtensionDetail() {
        detailJob?.cancel()
        updateCheckJob?.cancel()
        _editorState.value = _editorState.value?.copy(
            detailExtensionId = null,
            detailErrorMessage = null,
            detailUpdateError = null
        )
    }

    fun checkForExtensionUpdate(extensionId: String) {
        val current = _editorState.value ?: return
        val cleanBaseId = extensionId.trim().substringBefore('@')
        val baseLower = cleanBaseId.lowercase()
        val ns = cleanBaseId.substringBefore('.')
        val name = cleanBaseId.substringAfter('.', "")
        if (ns.isBlank() || name.isBlank()) return

        val installedVersion = current.diskExtensions
            .firstOrNull { ExtensionSyncManager.baseIdLower(it.id) == baseLower }?.version
            ?: current.selectedExtensions
                .firstOrNull { ExtensionSyncManager.baseIdLower(it.id) == baseLower }?.version
                .orEmpty()

        updateCheckJob?.cancel()
        _editorState.value = current.copy(
            isCheckingUpdate = true,
            detailUpdateChecked = false,
            detailUpdateResult = null,
            detailUpdateError = null
        )

        updateCheckJob = viewModelScope.launch {
            val result = openVsxClient.fetchDetail(
                ns,
                name,
                version = null,
                allowUnsupportedFallback = false
            )
            if (!isActive || _editorState.value?.detailExtensionId != cleanBaseId) return@launch
            val latest = _editorState.value ?: return@launch

            result.fold(
                onSuccess = { remote ->
                    val newerAvailable = remote != null &&
                        remote.version.isNotBlank() &&
                        (installedVersion.isBlank() || OpenVsxClient.compareVersions(remote.version, installedVersion) > 0)
                    _editorState.value = latest.copy(
                        isCheckingUpdate = false,
                        detailUpdateChecked = true,
                        detailMetadata = remote ?: latest.detailMetadata,
                        detailUpdateResult = if (newerAvailable) remote else null,
                        detailUpdateError = null
                    )
                },
                onFailure = { err ->
                    _editorState.value = latest.copy(
                        isCheckingUpdate = false,
                        detailUpdateChecked = false,
                        detailUpdateError = err.message ?: "Failed to check for updates."
                    )
                }
            )
        }
    }

    fun applyExtensionUpdate(remote: OpenVsxSearchResult) {
        val current = _editorState.value ?: return
        val key = ExtensionSyncManager.baseIdLower(remote.id)
        var targetEnabled = true
        val updatedList = current.selectedExtensions.map { ext ->
            if (ExtensionSyncManager.baseIdLower(ext.id) == key) {
                targetEnabled = ext.enabled
                ext.copy(
                    id = if (remote.version.isNotBlank()) "${remote.id}@${remote.version}" else remote.id,
                    name = remote.displayName.ifBlank { ext.name },
                    version = remote.version,
                    sizeBytes = remote.sizeBytes ?: ext.sizeBytes,
                    inDesiredSet = true,
                    isInstalled = false,
                    targetPlatform = remote.targetPlatform ?: ext.targetPlatform,
                    forceReinstall = false
                )
            } else {
                ext
            }
        }
        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            pendingEnablementOverrides = current.pendingEnablementOverrides + (key to targetEnabled),
            detailUpdateResult = null,
            detailUpdateChecked = true
        )
    }

    fun loadExtensionIconBytes(iconUrl: String?, onLoaded: (ByteArray?) -> Unit) {
        if (iconUrl.isNullOrBlank()) {
            onLoaded(null)
            return
        }
        viewModelScope.launch {
            onLoaded(openVsxClient.fetchIconBytes(iconUrl))
        }
    }

    private fun hydrateMetadataForExtensions(items: List<SelectedExtension>) {
        for (ext in items) {
            if (!OpenVsxClient.isValidExtensionId(ext.id)) continue
            if (ext.name != ext.id && ext.sizeBytes != null) continue
            val key = ext.id.trim().lowercase()
            if (metadataJobs[key]?.isActive == true) continue
            metadataJobs[key] = viewModelScope.launch {
                val meta = openVsxClient.fetchMetadata(ext.id).getOrNull() ?: return@launch
                val current = _editorState.value ?: return@launch
                var changed = false
                val updated = current.selectedExtensions.map { existing ->
                    if (existing.id.equals(ext.id, ignoreCase = true)) {
                        val nextName = if (existing.name == existing.id && meta.displayName.isNotBlank()) {
                            meta.displayName
                        } else {
                            existing.name
                        }
                        val nextSize = existing.sizeBytes ?: meta.sizeBytes
                        if (nextName != existing.name || nextSize != existing.sizeBytes) {
                            changed = true
                            existing.copy(name = nextName, sizeBytes = nextSize)
                        } else {
                            existing
                        }
                    } else {
                        existing
                    }
                }
                if (changed) {
                    _editorState.value = current.copy(selectedExtensions = updated)
                }
            }
        }
    }

    private fun resolveItemSizeInBackground(id: String, version: String, downloadUrl: String?) {
        val key = "size:${id.trim().lowercase()}"
        if (metadataJobs[key]?.isActive == true) return
        metadataJobs[key] = viewModelScope.launch {
            val sizeBytes = openVsxClient.resolveSizeBytes(
                id = id,
                version = version,
                downloadUrl = downloadUrl
            ) ?: openVsxClient.fetchMetadata(id).getOrNull()?.sizeBytes ?: return@launch

            val current = _editorState.value ?: return@launch
            var changed = false
            val updated = current.selectedExtensions.map { existing ->
                if (existing.id.equals(id, ignoreCase = true) && existing.sizeBytes == null) {
                    changed = true
                    existing.copy(sizeBytes = sizeBytes)
                } else {
                    existing
                }
            }
            if (changed) {
                _editorState.value = current.copy(selectedExtensions = updated)
            }
        }
    }

    private fun probeReinstallCandidatesForDisk(disk: List<ExtensionSyncManager.DiskInstalledExtension>) {
        for (d in disk) {
            val baseId = d.id.trim().substringBefore('@')
            val key = baseId.lowercase()
            val needsCompatibleBuild = (d.compatibility?.hasUnsupportedNativeBinary == true) ||
                OpenVsxClient.isUnsupportedTargetPlatform(d.targetPlatform)
            if (!needsCompatibleBuild) continue
            val currentSnapshot = _editorState.value
            if (currentSnapshot != null && (
                    key in currentSnapshot.suppressedReinstallKeys ||
                    key in currentSnapshot.reinstallingExtensionIds ||
                    currentSnapshot.reinstallCandidates.containsKey(key)
                )
            ) {
                continue
            }
            val ns = baseId.substringBefore('.')
            val name = baseId.substringAfter('.', "")
            if (ns.isBlank() || name.isBlank()) continue
            if (reinstallProbeJobs[key]?.isActive == true) continue

            reinstallProbeJobs[key] = viewModelScope.launch {
                val candidate = openVsxClient.fetchDetail(
                    ns,
                    name,
                    version = null,
                    allowUnsupportedFallback = false
                ).getOrNull() ?: return@launch

                val resolvedTp = OpenVsxClient.normalizeTargetPlatform(candidate.targetPlatform)
                val diskTp = OpenVsxClient.normalizeTargetPlatform(d.targetPlatform)
                val isIdenticalBrokenBuild = d.compatibility?.hasUnsupportedNativeBinary == true &&
                    candidate.version.equals(d.version, ignoreCase = true) &&
                    resolvedTp != null &&
                    resolvedTp == diskTp
                if (isIdenticalBrokenBuild) return@launch

                val current = _editorState.value ?: return@launch
                if (key !in current.suppressedReinstallKeys &&
                    key !in current.reinstallingExtensionIds &&
                    !current.reinstallCandidates.containsKey(key)
                ) {
                    _editorState.value = current.copy(
                        reinstallCandidates = current.reinstallCandidates + (key to candidate)
                    )
                }
            }
        }
    }

    private fun stopExtensionBackgroundTasks() {
        syncScanJob?.cancel()
        syncScanJob = null
        syncDebounceJob?.cancel()
        syncDebounceJob = null
        syncGeneration++
        searchJob?.cancel()
        searchJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        detailJob?.cancel()
        detailJob = null
        updateCheckJob?.cancel()
        updateCheckJob = null
        searchGeneration++
        metadataJobs.values.forEach { it.cancel() }
        metadataJobs.clear()
        reinstallProbeJobs.values.forEach { it.cancel() }
        reinstallProbeJobs.clear()
        reinstallJobs.values.forEach { it.cancel() }
        reinstallJobs.clear()
        syncHandle?.stop()
        syncHandle = null
        dismissedInstalledLowerIds.clear()
    }

    override fun onCleared() {
        stopExtensionBackgroundTasks()
        super.onCleared()
    }

    fun requestCloseEditor() {
        val current = _editorState.value ?: return
        if (current.detailExtensionId != null) {
            closeExtensionDetail()
            return
        }
        if (current.isExtensionsManagerOpen) {
            closeExtensionsManager()
            return
        }
        if (current.hasUnsavedChanges()) {
            _showDiscardDialog.value = true
        } else {
            stopExtensionBackgroundTasks()
            _editorState.value = null
        }
    }

    fun dismissDiscardDialog() {
        _showDiscardDialog.value = false
    }

    fun confirmDiscardChanges() {
        stopExtensionBackgroundTasks()
        _showDiscardDialog.value = false
        _editorState.value = null
    }

    fun closeEditor() {
        stopExtensionBackgroundTasks()
        _showDiscardDialog.value = false
        _editorState.value = null
    }

    fun saveEditor(context: Context, isTargetRunning: Boolean = false): Boolean {
        val current = _editorState.value ?: return false
        val existing = InstanceStore.loadAll(context)

        val nameError = InstanceRecord.validateName(current.name, existing, current.editingId)
        val (normalizedFolder, folderError) = InstanceRecord.validateStartFolder(current.startFolder)
        val (normalizedJson, jsonError) = InstanceRecord.validateSettingsJson(current.settingsJson)
        val (parsedEnv, envError) = InstanceRecord.parseAndValidateEnvVars(current.envVarsText)
        val (parsedMemory, memoryError) = InstanceRecord.validateNodeMemoryMb(
            current.nodeMemoryMb,
            current.maxAllowedMemoryMb
        )

        if (nameError != null ||
            folderError != null ||
            jsonError != null ||
            envError != null ||
            memoryError != null ||
            parsedMemory == null
        ) {
            val firstErrorSection = when {
                nameError != null || folderError != null -> EditorSection.GENERAL
                jsonError != null || envError != null -> EditorSection.ENVIRONMENT
                else -> EditorSection.PERFORMANCE
            }
            _editorState.value = current.copy(
                nameError = nameError,
                startFolderError = folderError,
                settingsJsonError = jsonError,
                envVarsError = envError,
                nodeMemoryError = memoryError,
                selectedSection = firstErrorSection
            )
            return false
        }

        val targetId = current.editingId ?: UUID.randomUUID().toString()
        val manifestToSave = current.selectedExtensions
            .filter { it.inDesiredSet || it.isInstalled }
            .distinctBy { ExtensionSyncManager.baseIdLower(it.id) }
            .map { ext ->
                val baseId = ext.id.trim().substringBefore('@')
                val ver = ext.version.trim().ifBlank { ext.id.substringAfter('@', "").trim() }
                ManagedExtension(
                    id = baseId,
                    version = ver,
                    enabled = ext.enabled,
                    name = ext.name.ifBlank { baseId },
                    sizeBytes = ext.sizeBytes,
                    targetPlatform = OpenVsxClient.normalizeTargetPlatform(ext.targetPlatform),
                    forceReinstall = ext.forceReinstall
                )
            }
        val legacySpecs = manifestToSave.map {
            if (it.version.isNotBlank()) "${it.id}@${it.version}" else it.id
        }

        // Remove deleted extension folders from disk immediately when stopped (or keep queued for reconcile if running)
        if (!isTargetRunning && current.editingId != null && current.deletedExtensionIds.isNotEmpty()) {
            val existingRec = existing.firstOrNull { it.id == targetId }
            if (existingRec != null) {
                val paths = runCatching { InstanceStore.resolvePaths(context, existingRec) }.getOrNull()
                if (paths != null) {
                    for (delId in current.deletedExtensionIds) {
                        ExtensionInstaller.removeExtensionFromDisk(paths.extensionsDir, delId)
                    }
                }
            }
        }

        val updatedList = InstanceStore.updateUserFields(
            context = context,
            id = targetId,
            patch = InstanceStore.UserFieldsPatch(
                name = current.name.trim(),
                startFolder = normalizedFolder,
                settingsJson = normalizedJson,
                envVars = parsedEnv,
                nodeMemoryMb = parsedMemory,
                preinstalledExtensions = legacySpecs,
                extensionsManifest = manifestToSave,
                deletedExtensionIds = current.deletedExtensionIds,
                pendingEnablementOverrides = current.pendingEnablementOverrides,
                trustWorkspaceAutomatically = current.trustWorkspaceAutomatically
            )
        )
        _instances.value = updatedList
        if (!isTargetRunning) {
            updatedList.firstOrNull { it.id == targetId }?.let { savedRecord ->
                ServerInstaller.syncInstanceSettings(context, savedRecord)
            }
        }
        stopExtensionBackgroundTasks()
        _showDiscardDialog.value = false
        _editorState.value = null
        return true
    }

    fun requestDelete(record: InstanceRecord) {
        _deleteConfirmTarget.value = record
    }

    fun dismissDelete() {
        _deleteConfirmTarget.value = null
    }

    fun confirmDelete(context: Context, stopRunningCallback: suspend (String) -> Unit) {
        val target = _deleteConfirmTarget.value ?: return
        _deleteConfirmTarget.value = null
        viewModelScope.launch {
            try {
                stopRunningCallback(target.id)
            } finally {
                _instances.value = InstanceStore.deleteInstance(context, target.id)
            }
        }
    }

    fun showLimitReached() {
        _showLimitDialog.value = true
    }

    fun dismissLimitDialog() {
        _showLimitDialog.value = false
    }
}
