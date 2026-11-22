package com.example

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * ViewModel holding Instance Hub list state, live server status snapshots, dialogs, and
 * rotation-safe editor form fields with unsaved-change tracking.
 */
class HubViewModel : ViewModel() {

    data class EditorUiState(
        val editingId: String? = null,
        val name: String = "",
        val startFolder: String = "",
        val activeFolder: ActiveFolder? = null,
        val settingsJson: String = "",
        val envVarsText: String = "",
        val nodeMemoryMb: String = InstanceRecord.DEFAULT_NODE_MEMORY_MB.toString(),
        val extensionsText: String = "",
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
        val initialExtensionsText: String = "",
        val nameError: String? = null,
        val startFolderError: String? = null,
        val settingsJsonError: String? = null,
        val envVarsError: String? = null,
        val nodeMemoryError: String? = null,
        val extensionsError: String? = null
    ) {
        fun hasUnsavedChanges(): Boolean =
            name != initialName ||
                startFolder != initialStartFolder ||
                settingsJson != initialSettingsJson ||
                envVarsText != initialEnvVarsText ||
                nodeMemoryMb != initialNodeMemoryMb ||
                extensionsText != initialExtensionsText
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

    fun reloadInstances(context: Context) {
        _instances.value = InstanceStore.loadAll(context)
    }

    fun updateServiceStates(states: Map<String, ServerService.ServerState>) {
        _instanceStates.value = states
    }

    fun openCreateEditor(context: Context) {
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
        val (defaultMb, maxMb) = InstanceRecord.getDeviceRamBoundsMb(context)
        val initialFolder = record.startFolder.orEmpty()
        val initialJson = record.settingsJson.orEmpty()
        val initialEnv = InstanceRecord.formatEnvVars(record.envVars)
        val initialMem = record.nodeMemoryMb.toString()
        val initialExts = record.preinstalledExtensions.joinToString("\n")
        _showDiscardDialog.value = false
        _editorState.value = EditorUiState(
            editingId = record.id,
            name = record.name,
            startFolder = initialFolder,
            activeFolder = record.activeFolder,
            settingsJson = initialJson,
            envVarsText = initialEnv,
            nodeMemoryMb = initialMem,
            extensionsText = initialExts,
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
            initialExtensionsText = initialExts
        )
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

    fun onExtensionsChanged(value: String) {
        _editorState.value = _editorState.value?.copy(extensionsText = value, extensionsError = null)
    }

    fun requestCloseEditor() {
        val current = _editorState.value ?: return
        if (current.hasUnsavedChanges()) {
            _showDiscardDialog.value = true
        } else {
            _editorState.value = null
        }
    }

    fun dismissDiscardDialog() {
        _showDiscardDialog.value = false
    }

    fun confirmDiscardChanges() {
        _showDiscardDialog.value = false
        _editorState.value = null
    }

    fun closeEditor() {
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
        val (parsedExts, extsError) = InstanceRecord.parseAndValidateExtensions(current.extensionsText)

        if (nameError != null ||
            folderError != null ||
            jsonError != null ||
            envError != null ||
            memoryError != null ||
            extsError != null ||
            parsedMemory == null
        ) {
            _editorState.value = current.copy(
                nameError = nameError,
                startFolderError = folderError,
                settingsJsonError = jsonError,
                envVarsError = envError,
                nodeMemoryError = memoryError,
                extensionsError = extsError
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
