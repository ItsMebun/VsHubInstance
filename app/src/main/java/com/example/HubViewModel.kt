package com.example

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * ViewModel holding Instance Hub list state, live server status snapshots, dialogs, and
 * rotation-safe editor form fields with unsaved-change tracking.
 */
class HubViewModel @JvmOverloads constructor(
    private val openVsxClient: OpenVsxClient = OpenVsxClient(),
    private val searchDebounceMs: Long = 300L
) : ViewModel() {

    data class EditorUiState(
        val editingId: String? = null,
        val name: String = "",
        val startFolder: String = "",
        val activeFolder: ActiveFolder? = null,
        val settingsJson: String = "",
        val envVarsText: String = "",
        val nodeMemoryMb: String = InstanceRecord.DEFAULT_NODE_MEMORY_MB.toString(),
        val selectedExtensions: List<SelectedExtension> = emptyList(),
        val defaultMemoryMb: Int = InstanceRecord.DEFAULT_NODE_MEMORY_MB,
        val maxAllowedMemoryMb: Int = 4096,
        val existingPort: Int = 0,
        val existingLastActiveAt: Long = 0L,
        val usesLegacyPaths: Boolean = false,
        val initialName: String = "",
        val initialStartFolder: String = "",
        val initialSettingsJson: String = "",
        val initialEnvVarsText: String = "",
        val initialNodeMemoryMb: String = InstanceRecord.DEFAULT_NODE_MEMORY_MB.toString(),
        val initialExtensions: List<String> = emptyList(),
        val nameError: String? = null,
        val startFolderError: String? = null,
        val settingsJsonError: String? = null,
        val envVarsError: String? = null,
        val nodeMemoryError: String? = null,
        val extensionSearchQuery: String = "",
        val extensionSearchResults: List<OpenVsxSearchResult> = emptyList(),
        val isSearchingExtensions: Boolean = false,
        val extensionSearchUnavailable: Boolean = false,
        val extensionManualError: String? = null
    ) {
        fun hasUnsavedChanges(): Boolean =
            name != initialName ||
                startFolder != initialStartFolder ||
                settingsJson != initialSettingsJson ||
                envVarsText != initialEnvVarsText ||
                nodeMemoryMb != initialNodeMemoryMb ||
                OpenVsxClient.toExtensionIdList(selectedExtensions) != initialExtensions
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

    private var searchJob: Job? = null
    private var searchGeneration: Long = 0L
    private val metadataJobs = mutableMapOf<String, Job>()
    private var syncHandle: ExtensionSyncManager.SyncHandle? = null
    private val dismissedInstalledLowerIds = mutableSetOf<String>()

    fun reloadInstances(context: Context) {
        _instances.value = InstanceStore.loadAll(context)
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
            initialNodeMemoryMb = defaultText
        )
    }

    fun openEditEditor(context: Context, record: InstanceRecord) {
        stopExtensionBackgroundTasks()
        val (defaultMb, maxMb) = InstanceRecord.getDeviceRamBoundsMb(context)
        val initialFolder = record.startFolder.orEmpty()
        val initialJson = record.settingsJson.orEmpty()
        val initialEnv = InstanceRecord.formatEnvVars(record.envVars)
        val initialMem = record.nodeMemoryMb.toString()
        val initialExtIds = record.preinstalledExtensions
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val initialSelected = OpenVsxClient.parseExtensionsString(initialExtIds.joinToString("\n"))

        _showDiscardDialog.value = false
        _editorState.value = EditorUiState(
            editingId = record.id,
            name = record.name,
            startFolder = initialFolder,
            activeFolder = record.activeFolder,
            settingsJson = initialJson,
            envVarsText = initialEnv,
            nodeMemoryMb = initialMem,
            selectedExtensions = initialSelected,
            defaultMemoryMb = defaultMb,
            maxAllowedMemoryMb = maxMb,
            existingPort = record.effectiveStablePort(),
            existingLastActiveAt = record.lastActiveAt,
            usesLegacyPaths = record.usesLegacyPaths,
            initialName = record.name,
            initialStartFolder = initialFolder,
            initialSettingsJson = initialJson,
            initialEnvVarsText = initialEnv,
            initialNodeMemoryMb = initialMem,
            initialExtensions = OpenVsxClient.toExtensionIdList(initialSelected)
        )

        handleSync(context, record)
        hydrateMetadataForExtensions(_editorState.value?.selectedExtensions.orEmpty())
    }

    /**
     * Real event-driven sync for existing instances using [ExtensionSyncManager.handleSync].
     * Watches `<ipcDir>/installed-extensions.json` via Android [android.os.FileObserver] (no polling loop,
     * no WebSocket server) and merges installed extensions into the editor state as they arrive.
     */
    fun handleSync(context: Context, record: InstanceRecord) {
        syncHandle?.stop()
        syncHandle = null
        val paths = try {
            InstanceStore.resolvePaths(context, record)
        } catch (_: Exception) {
            return
        }
        val targetEditingId = record.id
        syncHandle = ExtensionSyncManager.handleSync(
            ipcDir = paths.ipcDir,
            extensionsDir = paths.extensionsDir
        ) { installed ->
            viewModelScope.launch {
                applyInstalledSyncSnapshot(targetEditingId, installed)
            }
        }
    }

    internal fun applyInstalledSyncSnapshot(
        editingId: String,
        installed: List<ExtensionSyncManager.InstalledExtensionInfo>
    ) {
        val current = _editorState.value ?: return
        if (current.editingId != editingId) return

        val installedBaseKeys = installed.map { ExtensionSyncManager.baseIdLower(it.id) }.toSet()
        // If an extension was uninstalled inside VS Code, allow future re-installs to re-appear.
        dismissedInstalledLowerIds.retainAll(installedBaseKeys)

        val merged = ExtensionSyncManager.mergeExtensions(
            current = current.selectedExtensions,
            installed = installed,
            dismissedInstalledLowerIds = dismissedInstalledLowerIds
        )
        val filteredResults = filterOutSelected(current.extensionSearchResults, merged)
        _editorState.value = current.copy(
            selectedExtensions = merged,
            extensionSearchResults = filteredResults
        )
        hydrateMetadataForExtensions(merged.filter { it.sizeBytes == null })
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

    fun onNodeMemoryChanged(value: String) {
        val numericOnly = value.filter { it.isDigit() }
        _editorState.value = _editorState.value?.copy(nodeMemoryMb = numericOnly, nodeMemoryError = null)
    }

    fun onExtensionSearchQueryChanged(query: String) {
        searchJob?.cancel()
        val gen = ++searchGeneration
        val current = _editorState.value ?: return
        val trimmed = query.trim()

        if (trimmed.isEmpty()) {
            _editorState.value = current.copy(
                extensionSearchQuery = query,
                extensionSearchResults = emptyList(),
                isSearchingExtensions = false,
                extensionSearchUnavailable = false,
                extensionManualError = null
            )
            return
        }

        _editorState.value = current.copy(
            extensionSearchQuery = query,
            isSearchingExtensions = true,
            extensionManualError = null
        )

        searchJob = viewModelScope.launch {
            if (searchDebounceMs > 0L) {
                delay(searchDebounceMs)
            }
            val result = openVsxClient.search(trimmed, OpenVsxClient.DEFAULT_SEARCH_LIMIT)
            if (!isActive || gen != searchGeneration) return@launch

            val latest = _editorState.value ?: return@launch
            if (gen != searchGeneration) return@launch

            result.fold(
                onSuccess = { items ->
                    val filtered = filterOutSelected(items, latest.selectedExtensions)
                    _editorState.value = latest.copy(
                        extensionSearchResults = filtered,
                        isSearchingExtensions = false,
                        extensionSearchUnavailable = false
                    )
                },
                onFailure = {
                    _editorState.value = latest.copy(
                        extensionSearchResults = emptyList(),
                        isSearchingExtensions = false,
                        extensionSearchUnavailable = true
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
                sizeBytes = item.sizeBytes ?: prev.sizeBytes,
                inDesiredSet = true
            )
        } else {
            updatedList.add(
                SelectedExtension(
                    id = item.id,
                    name = item.displayName.ifBlank { item.id },
                    sizeBytes = item.sizeBytes,
                    isInstalled = false,
                    inDesiredSet = true
                )
            )
        }

        val updatedResults = filterOutSelected(current.extensionSearchResults, updatedList)
        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            extensionSearchResults = updatedResults,
            extensionManualError = null
        )

        if (item.sizeBytes == null) {
            resolveItemSizeInBackground(item.id, item.version, item.downloadUrl)
        }
    }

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

        val existingIdx = current.selectedExtensions.indexOfFirst {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }
        val updatedList = current.selectedExtensions.toMutableList()
        if (existingIdx >= 0) {
            val prev = updatedList[existingIdx]
            updatedList[existingIdx] = prev.copy(inDesiredSet = true)
        } else {
            updatedList.add(
                SelectedExtension(
                    id = raw,
                    name = raw,
                    sizeBytes = null,
                    isInstalled = false,
                    inDesiredSet = true
                )
            )
        }

        val updatedResults = filterOutSelected(current.extensionSearchResults, updatedList)
        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            extensionSearchQuery = "",
            extensionSearchResults = updatedResults,
            isSearchingExtensions = false,
            extensionManualError = null
        )
        hydrateMetadataForExtensions(listOfNotNull(updatedList.firstOrNull {
            ExtensionSyncManager.baseIdLower(it.id) == key
        }))
        return true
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
        _editorState.value = current.copy(
            selectedExtensions = updatedList,
            extensionSearchResults = filterOutSelected(current.extensionSearchResults, updatedList)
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

    private fun filterOutSelected(
        results: List<OpenVsxSearchResult>,
        selected: List<SelectedExtension>
    ): List<OpenVsxSearchResult> {
        if (results.isEmpty() || selected.isEmpty()) return results
        val selectedKeys = selected.map { ExtensionSyncManager.baseIdLower(it.id) }.toSet()
        return results.filterNot { ExtensionSyncManager.baseIdLower(it.id) in selectedKeys }
    }

    private fun stopExtensionBackgroundTasks() {
        searchJob?.cancel()
        searchJob = null
        searchGeneration++
        metadataJobs.values.forEach { it.cancel() }
        metadataJobs.clear()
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

    fun saveEditor(context: Context): Boolean {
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
        // Convert structured extension list back into the original newline-separated format.
        val serializedExtensions = OpenVsxClient.toExtensionsString(current.selectedExtensions)
        val (parsedExts, _) = InstanceRecord.parseAndValidateExtensions(serializedExtensions)

        if (nameError != null ||
            folderError != null ||
            jsonError != null ||
            envError != null ||
            memoryError != null ||
            parsedMemory == null
        ) {
            _editorState.value = current.copy(
                nameError = nameError,
                startFolderError = folderError,
                settingsJsonError = jsonError,
                envVarsError = envError,
                nodeMemoryError = memoryError
            )
            return false
        }

        val targetId = current.editingId ?: UUID.randomUUID().toString()
        _instances.value = InstanceStore.updateUserFields(
            context = context,
            id = targetId,
            patch = InstanceStore.UserFieldsPatch(
                name = current.name.trim(),
                startFolder = normalizedFolder,
                settingsJson = normalizedJson,
                envVars = parsedEnv,
                nodeMemoryMb = parsedMemory,
                preinstalledExtensions = parsedExts
            )
        )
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
