package com.example

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Launcher Activity presenting the redesigned Material 3 Instance Hub where users create,
 * edit, open, stop, and delete isolated VSCodium instances.
 */
class HubActivity : ComponentActivity() {

    companion object {
        private const val TAG = "HubActivity"
    }

    private val viewModel: HubViewModel by viewModels()
    private var serverService: ServerService? = null
    private var isBound: Boolean = false
    private var serviceStateJob: Job? = null
    private var storeRevisionJob: Job? = null
    private var skipNextOnResumeReload: Boolean = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val bound = (service as? ServerService.LocalBinder)?.getService() ?: return
            serverService = bound
            isBound = true
            serviceStateJob?.cancel()
            serviceStateJob = lifecycleScope.launch {
                bound.instanceStates.collectLatest { states ->
                    viewModel.updateServiceStates(states)
                }
            }
            storeRevisionJob?.cancel()
            storeRevisionJob = lifecycleScope.launch {
                bound.instanceStoreRevision.drop(1).collectLatest {
                    viewModel.reloadInstancesAsync(this@HubActivity)
                    viewModel.refreshDiskExtensions(this@HubActivity)
                }
            }
            lifecycleScope.launch {
                bound.refreshRunningStates()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceStateJob?.cancel()
            serviceStateJob = null
            storeRevisionJob?.cancel()
            storeRevisionJob = null
            serverService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val createStartMs = SystemClock.elapsedRealtime()
        Trace.beginSection("HubActivity.onCreate")
        try {
            super.onCreate(savedInstanceState)
            enableEdgeToEdge()

            skipNextOnResumeReload = true
            viewModel.reloadInstancesAsync(this) { loadMs ->
                Log.d(TAG, "[StartupTiming] instances_loaded_async_ms=$loadMs")
            }
            bindServerService()

            setContent {
                val darkTheme = isSystemInDarkTheme()
                LaunchedEffect(Unit) {
                    Log.d(TAG, "[StartupTiming] first_compose_ms=${SystemClock.elapsedRealtime() - createStartMs}")
                }
                LaunchedEffect(darkTheme) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.auto(
                            AndroidColor.TRANSPARENT,
                            AndroidColor.TRANSPARENT
                        ) { darkTheme },
                        navigationBarStyle = SystemBarStyle.auto(
                            AndroidColor.TRANSPARENT,
                            AndroidColor.TRANSPARENT
                        ) { darkTheme }
                    )
                }
                HubTheme(darkTheme = darkTheme) {
                    HubRootScreen(
                        viewModel = viewModel,
                        onOpenInstance = { record -> openInstance(record) },
                        onStopInstance = { id -> serverService?.stopInstance(id) },
                        onCreateInstance = { viewModel.openCreateEditor(this) },
                        onConfigureInstance = { record -> viewModel.openEditEditor(this, record) },
                        onSaveEditor = {
                            val editId = viewModel.editorState.value?.editingId
                            val isRunning = editId != null && viewModel.instanceStates.value[editId]?.isActive() == true
                            if (viewModel.saveEditor(this, isTargetRunning = isRunning) && isRunning) {
                                serverService?.onInstanceConfigUpdated(editId!!)
                            }
                        },
                        onConfirmDelete = {
                            viewModel.confirmDelete(this) { id -> serverService?.stopInstanceAndAwait(id) }
                        }
                    )
                }
            }
            val allFilesStartMs = SystemClock.elapsedRealtime()
            Trace.beginSection("HubActivity.allFilesCheck")
            try {
                AllFilesAccessHelper.requestOnColdStartIfNeeded(this)
            } finally {
                Trace.endSection()
            }
            Log.d(TAG, "[StartupTiming] all_files_check_ms=${SystemClock.elapsedRealtime() - allFilesStartMs}")
        } finally {
            Trace.endSection()
        }
        Log.d(TAG, "[StartupTiming] onCreate_main_ms=${SystemClock.elapsedRealtime() - createStartMs}")
    }

    override fun onResume() {
        super.onResume()
        if (skipNextOnResumeReload) {
            skipNextOnResumeReload = false
        } else {
            viewModel.reloadInstancesAsync(this)
            viewModel.refreshDiskExtensions(this)
        }
        serverService?.let { bound ->
            viewModel.updateServiceStates(bound.instanceStates.value)
            lifecycleScope.launch {
                bound.refreshRunningStates()
            }
        }
    }

    private fun bindServerService() {
        val intent = Intent(this, ServerService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    internal fun openInstance(record: InstanceRecord) {
        val activeFromStates = viewModel.instanceStates.value.count { it.value.isActive() }
        val isAlreadyRunning = viewModel.instanceStates.value[record.id]?.isActive() == true
        val canStart = serverService?.canStartAnother(record.id)
            ?: (isAlreadyRunning || activeFromStates < ServerService.MAX_RUNNING_INSTANCES)

        if (!canStart) {
            viewModel.showLimitReached()
            return
        }
        startActivity(InstanceActivity.createIntent(this, record.id))
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceStateJob?.cancel()
        storeRevisionJob?.cancel()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }
}

@Composable
fun HubRootScreen(
    viewModel: HubViewModel,
    onOpenInstance: (InstanceRecord) -> Unit,
    onStopInstance: (String) -> Unit,
    onCreateInstance: () -> Unit,
    onConfigureInstance: (InstanceRecord) -> Unit,
    onSaveEditor: () -> Unit,
    onConfirmDelete: () -> Unit
) {
    val instances by viewModel.instances.collectAsState()
    val instanceStates by viewModel.instanceStates.collectAsState()
    val editorState by viewModel.editorState.collectAsState()
    val deleteTarget by viewModel.deleteConfirmTarget.collectAsState()
    val showLimitDialog by viewModel.showLimitDialog.collectAsState()
    val showDiscardDialog by viewModel.showDiscardDialog.collectAsState()

    val colors = HubTokens.colors
    val activeEditor = editorState
    val density = LocalDensity.current
    val hostView = LocalView.current
    var rootWidthPx by remember(hostView) { mutableIntStateOf(hostView.width) }
    var rootHeightPx by remember(hostView) { mutableIntStateOf(hostView.height) }
    val unshrunkRootHeightByWidth = remember(hostView) { mutableStateMapOf<Int, Int>() }

    DisposableEffect(hostView) {
        rootWidthPx = hostView.width
        rootHeightPx = hostView.height
        val listener = android.view.View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.width != rootWidthPx) rootWidthPx = v.width
            if (v.height != rootHeightPx) rootHeightPx = v.height
        }
        hostView.addOnLayoutChangeListener(listener)
        onDispose { hostView.removeOnLayoutChangeListener(listener) }
    }

    val rootImeBottomPx = WindowInsets.ime.getBottom(density)
    if (rootImeBottomPx == 0 && rootWidthPx > 0 && rootHeightPx > 0) {
        val prev = unshrunkRootHeightByWidth[rootWidthPx] ?: 0
        if (rootHeightPx > prev) {
            unshrunkRootHeightByWidth[rootWidthPx] = rootHeightPx
        }
    }

    val context = LocalContext.current
    if (activeEditor != null) {
        val isEditingRunning = activeEditor.editingId != null &&
            instanceStates[activeEditor.editingId]?.isActive() == true
        if (activeEditor.isExtensionsManagerOpen) {
            ExtensionsManagerScreen(
                state = activeEditor,
                isTargetRunning = isEditingRunning,
                onBack = viewModel::closeExtensionsManager,
                onSelectTab = viewModel::selectExtensionsManagerTab,
                onSearchQueryChanged = viewModel::onExtensionSearchQueryChanged,
                onRetryBrowse = viewModel::retryBrowseSearch,
                onLoadMoreBrowse = viewModel::loadNextBrowsePage,
                onInstallSearchResult = viewModel::onAddSearchResult,
                onAddManualExtension = { viewModel.onAddManualExtension() },
                onToggleExtensionEnabled = viewModel::onToggleExtensionEnabled,
                onRequestDeleteExtension = viewModel::requestDeleteExtension,
                onConfirmDeleteExtension = viewModel::confirmDeleteExtension,
                onDismissDeleteExtension = viewModel::dismissDeleteExtension,
                onOpenDetail = viewModel::openExtensionDetail,
                onCloseDetail = viewModel::closeExtensionDetail,
                onRetryDetail = viewModel::retryExtensionDetail,
                onCheckForUpdate = viewModel::checkForExtensionUpdate,
                onApplyUpdate = viewModel::applyExtensionUpdate,
                onLoadIcon = viewModel::loadExtensionIconBytes,
                onReinstallCompatible = { extId -> viewModel.reinstallCompatibleExtension(extId, context) },
                rootWidthPx = rootWidthPx,
                rootHeightPx = rootHeightPx,
                unshrunkRootHeightByWidth = unshrunkRootHeightByWidth
            )
        } else {
            BackHandler { viewModel.requestCloseEditor() }
            InstanceEditorScreen(
                state = activeEditor,
                isEditingRunning = isEditingRunning,
                onBack = { viewModel.requestCloseEditor() },
                onSelectSection = viewModel::selectSection,
                onNameChanged = viewModel::onNameChanged,
                onStartFolderChanged = viewModel::onStartFolderChanged,
                onSettingsJsonChanged = viewModel::onSettingsJsonChanged,
                onEnvVarsChanged = viewModel::onEnvVarsChanged,
                onTrustWorkspaceAutomaticallyChanged = viewModel::onTrustWorkspaceAutomaticallyChanged,
                onNodeMemoryChanged = viewModel::onNodeMemoryChanged,
                onNodeMemorySliderChanged = viewModel::onNodeMemorySliderChanged,
                onOpenExtensionsManager = { viewModel.openExtensionsManager(context) },
                onSave = onSaveEditor,
                rootWidthPx = rootWidthPx,
                rootHeightPx = rootHeightPx,
                unshrunkRootHeightByWidth = unshrunkRootHeightByWidth
            )
        }
    } else {
        InstanceListScreen(
            instances = instances,
            instanceStates = instanceStates,
            onCreateInstance = onCreateInstance,
            onOpenInstance = onOpenInstance,
            onConfigureInstance = onConfigureInstance,
            onStopInstance = onStopInstance,
            onRequestDelete = viewModel::requestDelete
        )
    }

    if (deleteTarget != null) {
        val isDeleteTargetRunning = instanceStates[deleteTarget?.id]?.isActive() == true
        AlertDialog(
            onDismissRequest = viewModel::dismissDelete,
            modifier = Modifier.testTag("hub_delete_confirm_dialog"),
            shape = RoundedCornerShape(12.dp),
            containerColor = colors.surface,
            titleContentColor = colors.text,
            textContentColor = colors.secondaryText,
            tonalElevation = 0.dp,
            title = {
                Text(
                    text = stringResource(R.string.hub_delete_title),
                    style = MaterialTheme.typography.titleMedium
                )
            },
            text = {
                Text(
                    text = stringResource(
                        if (isDeleteTargetRunning) R.string.hub_delete_running_message else R.string.hub_delete_message,
                        deleteTarget?.name.orEmpty()
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirmDelete,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("hub_delete_confirm_button")
                ) {
                    Text(
                        text = stringResource(R.string.hub_action_delete),
                        color = colors.danger
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = viewModel::dismissDelete,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("hub_delete_cancel_button")
                ) {
                    Text(
                        text = stringResource(R.string.hub_action_cancel),
                        color = colors.text
                    )
                }
            }
        )
    }

    if (showLimitDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissLimitDialog,
            modifier = Modifier.testTag("hub_limit_dialog"),
            shape = RoundedCornerShape(12.dp),
            containerColor = colors.surface,
            titleContentColor = colors.text,
            textContentColor = colors.secondaryText,
            tonalElevation = 0.dp,
            title = {
                Text(
                    text = stringResource(R.string.hub_limit_title),
                    style = MaterialTheme.typography.titleMedium
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.hub_limit_message),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = viewModel::dismissLimitDialog,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("hub_limit_ok_button")
                ) {
                    Text(
                        text = stringResource(R.string.hub_action_ok),
                        color = colors.accent
                    )
                }
            }
        )
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDiscardDialog,
            modifier = Modifier.testTag("hub_discard_dialog"),
            shape = RoundedCornerShape(12.dp),
            containerColor = colors.surface,
            titleContentColor = colors.text,
            textContentColor = colors.secondaryText,
            tonalElevation = 0.dp,
            title = {
                Text(
                    text = stringResource(R.string.hub_discard_title),
                    style = MaterialTheme.typography.titleMedium
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.hub_discard_message),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = viewModel::confirmDiscardChanges,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("hub_discard_confirm_button")
                ) {
                    Text(
                        text = stringResource(R.string.hub_discard_confirm),
                        color = colors.accent
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = viewModel::dismissDiscardDialog,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("hub_discard_keep_button")
                ) {
                    Text(
                        text = stringResource(R.string.hub_discard_keep),
                        color = colors.text
                    )
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InstanceListScreen(
    instances: List<InstanceRecord>,
    instanceStates: Map<String, ServerService.ServerState>,
    onCreateInstance: () -> Unit,
    onOpenInstance: (InstanceRecord) -> Unit,
    onConfigureInstance: (InstanceRecord) -> Unit,
    onStopInstance: (String) -> Unit,
    onRequestDelete: (InstanceRecord) -> Unit
) {
    val colors = HubTokens.colors
    var openMenuInstanceId by rememberSaveable { mutableStateOf<String?>(null) }

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.hub_title),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.background,
                    scrolledContainerColor = colors.background,
                    titleContentColor = colors.text
                )
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    openMenuInstanceId = null
                    onCreateInstance()
                },
                shape = RoundedCornerShape(20.dp),
                containerColor = colors.accent,
                contentColor = colors.onAccent,
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = 0.dp,
                    pressedElevation = 0.dp,
                    focusedElevation = 0.dp,
                    hoveredElevation = 0.dp
                ),
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .testTag("hub_new_fab"),
                icon = {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null
                    )
                },
                text = {
                    Text(text = stringResource(R.string.hub_new_instance))
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            if (instances.isEmpty()) {
                Box(
                    modifier = Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.hub_empty_state),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.secondaryText,
                        modifier = Modifier.testTag("hub_empty_state_text")
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(instances, key = { it.id }) { instance ->
                        val isRunning = instanceStates[instance.id]?.isActive() == true
                        InstanceRow(
                            instance = instance,
                            isRunning = isRunning,
                            menuExpanded = openMenuInstanceId == instance.id,
                            onOpenMenu = { openMenuInstanceId = instance.id },
                            onDismissMenu = {
                                if (openMenuInstanceId == instance.id) {
                                    openMenuInstanceId = null
                                }
                            },
                            onOpen = {
                                openMenuInstanceId = null
                                onOpenInstance(instance)
                            },
                            onConfigure = {
                                openMenuInstanceId = null
                                onConfigureInstance(instance)
                            },
                            onStop = {
                                openMenuInstanceId = null
                                onStopInstance(instance.id)
                            },
                            onDelete = {
                                openMenuInstanceId = null
                                onRequestDelete(instance)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InstanceRow(
    instance: InstanceRecord,
    isRunning: Boolean,
    menuExpanded: Boolean,
    onOpenMenu: () -> Unit,
    onDismissMenu: () -> Unit,
    onOpen: () -> Unit,
    onConfigure: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = HubTokens.colors
    val currentOnOpenMenu by rememberUpdatedState(onOpenMenu)
    val currentOnDismissMenu by rememberUpdatedState(onDismissMenu)
    val currentOnConfigure by rememberUpdatedState(onConfigure)
    val currentOnStop by rememberUpdatedState(onStop)
    val currentOnDelete by rememberUpdatedState(onDelete)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outline),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 72.dp)
            .clickable(onClick = onOpen)
            .testTag("hub_row_${instance.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = instance.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val targetDisplayPath = instance.displayNextOpenPath()
                val folderLabel = targetDisplayPath?.let { middleTruncatePath(it) }
                    ?: stringResource(R.string.hub_no_folder)
                Text(
                    text = folderLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("hub_row_target_folder_${instance.id}")
                )
            }

            if (isRunning) {
                Text(
                    text = stringResource(R.string.hub_status_running),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.accent,
                    maxLines = 1,
                    modifier = Modifier
                        .padding(start = 12.dp, end = 4.dp)
                        .testTag("hub_status_running_${instance.id}")
                )
            }

            Box {
                IconButton(
                    onClick = { currentOnOpenMenu() },
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("hub_overflow_${instance.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.hub_overflow_cd, instance.name),
                        tint = colors.secondaryText
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { currentOnDismissMenu() },
                    properties = PopupProperties(
                        focusable = true,
                        dismissOnBackPress = true,
                        dismissOnClickOutside = true
                    ),
                    shape = RoundedCornerShape(12.dp),
                    containerColor = colors.surface,
                    border = BorderStroke(1.dp, colors.outline),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.hub_action_configure),
                                color = colors.text
                            )
                        },
                        onClick = { currentOnConfigure() },
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("hub_configure_${instance.id}")
                    )
                    if (isRunning) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.hub_action_stop),
                                    color = colors.text
                                )
                            },
                            onClick = { currentOnStop() },
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("hub_stop_${instance.id}")
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.hub_action_delete),
                                color = colors.danger
                            )
                        },
                        onClick = { currentOnDelete() },
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("hub_delete_${instance.id}")
                    )
                }
            }
        }
    }
}

@Composable
private fun hubTonalTextFieldColors(): TextFieldColors {
    val colors = HubTokens.colors
    return TextFieldDefaults.colors(
        focusedContainerColor = colors.field,
        unfocusedContainerColor = colors.field,
        disabledContainerColor = colors.field,
        errorContainerColor = colors.field,
        focusedTextColor = colors.text,
        unfocusedTextColor = colors.text,
        disabledTextColor = colors.text,
        errorTextColor = colors.text,
        cursorColor = colors.accent,
        errorCursorColor = colors.danger,
        focusedLabelColor = colors.accent,
        unfocusedLabelColor = colors.secondaryText,
        errorLabelColor = colors.danger,
        focusedPlaceholderColor = colors.secondaryText,
        unfocusedPlaceholderColor = colors.secondaryText,
        focusedSupportingTextColor = colors.secondaryText,
        unfocusedSupportingTextColor = colors.secondaryText,
        errorSupportingTextColor = colors.danger,
        focusedSuffixColor = colors.secondaryText,
        unfocusedSuffixColor = colors.secondaryText,
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
        disabledIndicatorColor = Color.Transparent,
        errorIndicatorColor = Color.Transparent
    )
}

internal fun middleTruncatePath(raw: String, maxChars: Int = 52): String {
    if (raw.length <= maxChars || maxChars < 12) return raw
    val headLen = (maxChars - 1) / 2
    val tailLen = maxChars - 1 - headLen
    return raw.take(headLen) + "\u2026" + raw.takeLast(tailLen)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun InstanceEditorScreen(
    state: HubViewModel.EditorUiState,
    isEditingRunning: Boolean,
    onBack: () -> Unit,
    onNameChanged: (String) -> Unit,
    onStartFolderChanged: (String) -> Unit,
    onSettingsJsonChanged: (String) -> Unit,
    onEnvVarsChanged: (String) -> Unit,
    onNodeMemoryChanged: (String) -> Unit,
    onSelectSection: (HubViewModel.EditorSection) -> Unit = {},
    onTrustWorkspaceAutomaticallyChanged: (Boolean) -> Unit = {},
    onNodeMemorySliderChanged: (Int) -> Unit = {},
    onOpenExtensionsManager: () -> Unit = {},
    onExtensionSearchQueryChanged: (String) -> Unit = {},
    onAddSearchResult: (OpenVsxSearchResult) -> Unit = {},
    onAddManualExtension: () -> Unit = {},
    onRemoveExtension: (String) -> Unit = {},
    onLoadExtensionIcon: (String?, (ByteArray?) -> Unit) -> Unit = { _, cb -> cb(null) },
    onSave: () -> Unit,
    rootWidthPx: Int = 0,
    rootHeightPx: Int = 0,
    unshrunkRootHeightByWidth: Map<Int, Int> = emptyMap()
) {
    val colors = HubTokens.colors
    val context = LocalContext.current
    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {}
            StoragePathResolver.resolveTreeUriToPath(uri)?.let { resolved ->
                onStartFolderChanged(resolved)
            }
        }
    }

    val fieldColors = hubTonalTextFieldColors()
    val fieldShape = RoundedCornerShape(12.dp)
    val monospaceStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
    val density = LocalDensity.current
    val hostView = LocalView.current
    val fallbackRootView = hostView
    var localRootWidthPx by remember(fallbackRootView) { mutableIntStateOf(fallbackRootView.width) }
    var localRootHeightPx by remember(fallbackRootView) { mutableIntStateOf(fallbackRootView.height) }
    val localUnshrunkMap = remember(fallbackRootView) { mutableStateMapOf<Int, Int>() }

    if (rootWidthPx <= 0 || rootHeightPx <= 0) {
        DisposableEffect(fallbackRootView) {
            localRootWidthPx = fallbackRootView.width
            localRootHeightPx = fallbackRootView.height
            val listener = android.view.View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width != localRootWidthPx) localRootWidthPx = v.width
                if (v.height != localRootHeightPx) localRootHeightPx = v.height
            }
            fallbackRootView.addOnLayoutChangeListener(listener)
            onDispose { fallbackRootView.removeOnLayoutChangeListener(listener) }
        }
    }

    val effectiveWidthPx = if (rootWidthPx > 0) rootWidthPx else localRootWidthPx
    val effectiveHeightPx = if (rootHeightPx > 0) rootHeightPx else localRootHeightPx
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    if (rootWidthPx <= 0 && imeBottomPx == 0 && localRootWidthPx > 0 && localRootHeightPx > 0) {
        val prev = localUnshrunkMap[localRootWidthPx] ?: 0
        if (localRootHeightPx > prev) {
            localUnshrunkMap[localRootWidthPx] = localRootHeightPx
        }
    }
    val desiredBottomPx = maxOf(navBottomPx, imeBottomPx)
    val recordedUnshrunkPx = unshrunkRootHeightByWidth[effectiveWidthPx] ?: localUnshrunkMap[effectiveWidthPx] ?: 0
    val neededBottomPx = if (imeBottomPx > 0) {
        computeAdjustedImeBottomPaddingPx(
            desiredBottomPx = desiredBottomPx,
            unshrunkRootHeightPx = recordedUnshrunkPx,
            currentRootHeightPx = effectiveHeightPx
        )
    } else {
        0
    }
    val neededImeDp = with(density) { neededBottomPx.toDp() }
    val hasUnsavedChanges = state.hasUnsavedChanges()

    val sections = HubViewModel.EditorSection.entries
    val pagerState = rememberPagerState(
        initialPage = state.selectedSection.ordinal,
        pageCount = { sections.size }
    )
    var localSelectedSection by remember(state.editingId) { mutableStateOf(state.selectedSection) }
    LaunchedEffect(state.selectedSection) {
        localSelectedSection = state.selectedSection
    }
    LaunchedEffect(localSelectedSection) {
        val target = localSelectedSection.ordinal
        if (pagerState.currentPage != target) {
            pagerState.animateScrollToPage(target)
        }
    }
    val latestOnSelectSection by rememberUpdatedState(onSelectSection)
    LaunchedEffect(pagerState) {
        snapshotFlow { Triple(pagerState.settledPage, pagerState.targetPage, pagerState.isScrollInProgress) }
            .collect { (settled, target, scrolling) ->
                if (!scrolling && settled == target) {
                    val section = sections.getOrNull(settled)
                    if (section != null && section != localSelectedSection) {
                        localSelectedSection = section
                        latestOnSelectSection(section)
                    }
                }
            }
    }

    val generalHasError = state.nameError != null || state.startFolderError != null
    val envHasError = state.settingsJsonError != null || state.envVarsError != null
    val perfHasError = state.nodeMemoryError != null

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing
            .exclude(WindowInsets.ime)
            .exclude(WindowInsets.navigationBars),
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.background)
            ) {
                TopAppBar(
                    title = {
                        Text(
                            text = if (state.editingId == null) {
                                stringResource(R.string.hub_editor_create_title)
                            } else {
                                stringResource(R.string.hub_editor_edit_title)
                            },
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("editor_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.hub_editor_back_cd),
                                tint = colors.text
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = colors.background,
                        scrolledContainerColor = colors.background,
                        titleContentColor = colors.text
                    )
                )
                EditorTabBar(
                    selectedSection = localSelectedSection,
                    generalHasError = generalHasError,
                    envHasError = envHasError,
                    perfHasError = perfHasError,
                    onSelectSection = { section ->
                        localSelectedSection = section
                        onSelectSection(section)
                    }
                )
                HorizontalDivider(thickness = 1.dp, color = colors.outline)
            }
        },
        bottomBar = {
            // Stationary sticky bottom bar: respects navigation bar inset only, never shifts with IME or scroll
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.background)
                    .navigationBarsPadding()
            ) {
                HorizontalDivider(thickness = 1.dp, color = colors.outline)
                if (state.editingId != null && isEditingRunning && state.hasTrustOrExtensionChanges()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.tonalContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.hub_editor_reload_required_banner),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.accent,
                            modifier = Modifier
                                .widthIn(max = 640.dp)
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .testTag("editor_reload_required_banner")
                        )
                    }
                    HorizontalDivider(thickness = 1.dp, color = colors.outline)
                }
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .widthIn(max = 640.dp)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .semantics(mergeDescendants = false) {},
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (hasUnsavedChanges) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.testTag("editor_unsaved_indicator")
                                ) {
                                    TerminalUnsavedSpinner(color = colors.secondaryText)
                                    Text(
                                        text = stringResource(R.string.hub_editor_unsaved_label),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.secondaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = onBack,
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .testTag("editor_cancel_button")
                            ) {
                                Text(
                                    text = stringResource(R.string.hub_action_cancel),
                                    color = colors.text
                                )
                            }
                            Button(
                                onClick = onSave,
                                shape = RoundedCornerShape(20.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = colors.onAccent
                                ),
                                elevation = ButtonDefaults.buttonElevation(
                                    defaultElevation = 0.dp,
                                    pressedElevation = 0.dp,
                                    focusedElevation = 0.dp,
                                    hoveredElevation = 0.dp
                                ),
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .testTag("editor_save_button")
                            ) {
                                Text(stringResource(R.string.hub_editor_save))
                            }
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        val scrollExtraBottomDp = (neededImeDp - innerPadding.calculateBottomPadding()).coerceAtLeast(0.dp)

        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .testTag("editor_pager")
        ) { page ->
            val section = sections[page]
            val pageScrollState = rememberScrollState()
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(pageScrollState)
                    .padding(horizontal = 16.dp, vertical = 16.dp)
                    .padding(bottom = scrollExtraBottomDp),
                contentAlignment = Alignment.TopCenter
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxWidth()
                        .testTag("editor_tab_content_${section.name.lowercase()}"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    when (section) {
                        HubViewModel.EditorSection.GENERAL -> {
                            if (state.editingId != null && isEditingRunning) {
                                Text(
                                    text = stringResource(R.string.hub_editor_helper_restart),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.secondaryText,
                                    modifier = Modifier.testTag("editor_running_helper")
                                )
                            }

                            TextField(
                                value = state.name,
                                onValueChange = onNameChanged,
                                label = { Text(stringResource(R.string.hub_editor_name_label)) },
                                singleLine = true,
                                shape = fieldShape,
                                colors = fieldColors,
                                isError = state.nameError != null,
                                supportingText = {
                                    Text(state.nameError ?: stringResource(R.string.hub_editor_name_helper))
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_name_input")
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                TextField(
                                    value = state.startFolder,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text(stringResource(R.string.hub_editor_folder_label)) },
                                    trailingIcon = if (state.startFolder.isNotEmpty()) {
                                        {
                                            IconButton(
                                                onClick = { onStartFolderChanged("") },
                                                modifier = Modifier
                                                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                                    .testTag("editor_folder_clear_button")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Close,
                                                    contentDescription = stringResource(R.string.hub_editor_folder_clear_cd),
                                                    tint = colors.secondaryText
                                                )
                                            }
                                        }
                                    } else null,
                                    singleLine = true,
                                    shape = fieldShape,
                                    colors = fieldColors,
                                    isError = state.startFolderError != null,
                                    supportingText = {
                                        Text(state.startFolderError ?: stringResource(R.string.hub_editor_folder_helper))
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("editor_folder_input")
                                )
                                FilledTonalButton(
                                    onClick = { folderPickerLauncher.launch(null) },
                                    shape = RoundedCornerShape(20.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = colors.tonalContainer,
                                        contentColor = colors.text
                                    ),
                                    modifier = Modifier
                                        .padding(top = 4.dp)
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                        .testTag("editor_folder_browse_button")
                                ) {
                                    Text(stringResource(R.string.hub_editor_folder_browse))
                                }
                            }

                            if (state.editingId != null) {
                                val activePathDisplay = state.activeFolder?.path
                                    ?.let { middleTruncatePath(it) }
                                    ?: stringResource(R.string.hub_editor_current_folder_none)
                                TextField(
                                    value = activePathDisplay,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text(stringResource(R.string.hub_editor_current_folder_label)) },
                                    singleLine = true,
                                    shape = fieldShape,
                                    colors = fieldColors,
                                    supportingText = {
                                        Text(stringResource(R.string.hub_editor_current_folder_helper))
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("editor_current_folder_input")
                                )
                            }
                        }

                        HubViewModel.EditorSection.ENVIRONMENT -> {
                            Surface(
                                shape = fieldShape,
                                color = colors.field,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_trust_workspace_row")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 48.dp)
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.hub_editor_trust_workspace_label),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.text
                                        )
                                        Text(
                                            text = stringResource(R.string.hub_editor_trust_workspace_helper),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.secondaryText
                                        )
                                    }
                                    Switch(
                                        checked = state.trustWorkspaceAutomatically,
                                        onCheckedChange = onTrustWorkspaceAutomaticallyChanged,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = colors.onAccent,
                                            checkedTrackColor = colors.accent,
                                            uncheckedThumbColor = colors.secondaryText,
                                            uncheckedTrackColor = colors.surface
                                        ),
                                        modifier = Modifier.testTag("editor_trust_workspace_switch")
                                    )
                                }
                            }

                            TextField(
                                value = state.settingsJson,
                                onValueChange = onSettingsJsonChanged,
                                label = { Text(stringResource(R.string.hub_editor_settings_label)) },
                                placeholder = {
                                    Text(
                                        text = stringResource(R.string.hub_editor_settings_placeholder),
                                        fontFamily = FontFamily.Monospace
                                    )
                                },
                                textStyle = monospaceStyle,
                                shape = fieldShape,
                                colors = fieldColors,
                                minLines = 2,
                                maxLines = 8,
                                isError = state.settingsJsonError != null,
                                supportingText = {
                                    Text(state.settingsJsonError ?: stringResource(R.string.hub_editor_settings_helper))
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_settings_input")
                            )

                            TextField(
                                value = state.envVarsText,
                                onValueChange = onEnvVarsChanged,
                                label = { Text(stringResource(R.string.hub_editor_env_label)) },
                                placeholder = {
                                    Text(
                                        text = stringResource(R.string.hub_editor_env_placeholder),
                                        fontFamily = FontFamily.Monospace
                                    )
                                },
                                textStyle = monospaceStyle,
                                shape = fieldShape,
                                colors = fieldColors,
                                minLines = 2,
                                maxLines = 6,
                                isError = state.envVarsError != null,
                                supportingText = {
                                    Text(state.envVarsError ?: stringResource(R.string.hub_editor_env_helper))
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_env_input")
                            )
                        }

                        HubViewModel.EditorSection.PERFORMANCE -> {
                            val parsedCurrentMb = state.nodeMemoryMb.toIntOrNull()
                            val minMem = InstanceRecord.MIN_NODE_MEMORY_MB
                            val maxMem = state.maxAllowedMemoryMb.coerceAtLeast(minMem)
                            val sliderRangeMax = maxOf(maxMem, minMem + 64)
                            val sliderCurrentMb = (parsedCurrentMb ?: state.defaultMemoryMb).coerceIn(minMem, sliderRangeMax)
                            val presets = state.computeMemoryPresets()

                            Text(
                                text = stringResource(R.string.hub_editor_section_performance_desc),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.secondaryText
                            )

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val chipColors = FilterChipDefaults.filterChipColors(
                                    containerColor = colors.field,
                                    labelColor = colors.text,
                                    selectedContainerColor = colors.tonalContainer,
                                    selectedLabelColor = colors.accent
                                )
                                val chipBorder = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = false,
                                    borderColor = colors.outline,
                                    selectedBorderColor = colors.accent
                                )

                                FilterChip(
                                    selected = parsedCurrentMb == presets.lowMb,
                                    onClick = { onNodeMemorySliderChanged(presets.lowMb) },
                                    label = { Text(stringResource(R.string.hub_editor_memory_preset_low, presets.lowMb)) },
                                    colors = chipColors,
                                    border = chipBorder,
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("editor_memory_preset_low")
                                )
                                FilterChip(
                                    selected = parsedCurrentMb == presets.defaultMb,
                                    onClick = { onNodeMemorySliderChanged(presets.defaultMb) },
                                    label = { Text(stringResource(R.string.hub_editor_memory_preset_default, presets.defaultMb)) },
                                    colors = chipColors,
                                    border = chipBorder,
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("editor_memory_preset_default")
                                )
                                FilterChip(
                                    selected = parsedCurrentMb == presets.highMb,
                                    onClick = { onNodeMemorySliderChanged(presets.highMb) },
                                    label = { Text(stringResource(R.string.hub_editor_memory_preset_high, presets.highMb)) },
                                    colors = chipColors,
                                    border = chipBorder,
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("editor_memory_preset_high")
                                )
                            }

                            Slider(
                                value = sliderCurrentMb.toFloat(),
                                onValueChange = { raw ->
                                    val snapped = (((raw / 32f).roundToInt()) * 32).coerceIn(minMem, maxMem)
                                    onNodeMemorySliderChanged(snapped)
                                },
                                valueRange = minMem.toFloat()..sliderRangeMax.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = colors.accent,
                                    activeTrackColor = colors.accent,
                                    inactiveTrackColor = colors.outline
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_memory_slider")
                            )

                            TextField(
                                value = state.nodeMemoryMb,
                                onValueChange = onNodeMemoryChanged,
                                label = { Text(stringResource(R.string.hub_editor_memory_label)) },
                                placeholder = { Text(stringResource(R.string.hub_editor_memory_placeholder)) },
                                suffix = { Text(stringResource(R.string.hub_editor_memory_suffix)) },
                                singleLine = true,
                                shape = fieldShape,
                                colors = fieldColors,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                isError = state.nodeMemoryError != null,
                                supportingText = {
                                    Text(
                                        state.nodeMemoryError ?: stringResource(
                                            R.string.hub_editor_memory_helper,
                                            state.defaultMemoryMb,
                                            state.maxAllowedMemoryMb
                                        )
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_memory_input")
                            )
                        }

                        HubViewModel.EditorSection.EXTENSIONS -> {
                            val extSummary = state.extensionsCountAndSizeSummary()
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.surface,
                                border = BorderStroke(1.dp, colors.outline),
                                tonalElevation = 0.dp,
                                shadowElevation = 0.dp,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = stringResource(R.string.hub_editor_section_extensions_desc),
                                            style = MaterialTheme.typography.titleMedium,
                                            color = colors.text
                                        )
                                        Text(
                                            text = extSummary,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.accent,
                                            modifier = Modifier.testTag("editor_extensions_summary")
                                        )
                                    }

                                    Text(
                                        text = stringResource(R.string.hub_editor_extensions_applies_next_start),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.secondaryText,
                                        modifier = Modifier.testTag("editor_extensions_applies_helper")
                                    )

                                    FilledTonalButton(
                                        onClick = onOpenExtensionsManager,
                                        shape = RoundedCornerShape(20.dp),
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = colors.tonalContainer,
                                            contentColor = colors.accent
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                            .testTag("editor_manage_extensions_button")
                                    ) {
                                        Text(
                                            text = stringResource(R.string.hub_editor_manage_extensions),
                                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EditorTabBar(
    selectedSection: HubViewModel.EditorSection,
    generalHasError: Boolean,
    envHasError: Boolean,
    perfHasError: Boolean,
    onSelectSection: (HubViewModel.EditorSection) -> Unit
) {
    val colors = HubTokens.colors
    val tabScrollState = rememberScrollState()
    val tabs = listOf(
        Triple(HubViewModel.EditorSection.GENERAL, R.string.hub_editor_section_general, R.drawable.ic_tab_general),
        Triple(HubViewModel.EditorSection.ENVIRONMENT, R.string.hub_editor_section_environment, R.drawable.ic_tab_environment),
        Triple(HubViewModel.EditorSection.PERFORMANCE, R.string.hub_editor_section_performance, R.drawable.ic_tab_performance),
        Triple(HubViewModel.EditorSection.EXTENSIONS, R.string.hub_editor_section_extensions, R.drawable.ic_tab_extensions)
    )

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
        ) {
            val minSlotWidth = (maxWidth / tabs.size).coerceAtLeast(88.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(tabScrollState)
                    .selectableGroup()
                    .testTag("editor_tab_bar")
            ) {
                tabs.forEach { (section, labelRes, iconRes) ->
                    val selected = section == selectedSection
                    val hasError = when (section) {
                        HubViewModel.EditorSection.GENERAL -> generalHasError
                        HubViewModel.EditorSection.ENVIRONMENT -> envHasError
                        HubViewModel.EditorSection.PERFORMANCE -> perfHasError
                        HubViewModel.EditorSection.EXTENSIONS -> false
                    }
                    val bringIntoViewRequester = remember { BringIntoViewRequester() }
                    LaunchedEffect(selected) {
                        if (selected) {
                            bringIntoViewRequester.bringIntoView()
                        }
                    }

                    val pillColor = if (selected) {
                        if (hasError) colors.danger.copy(alpha = 0.22f) else colors.accent.copy(alpha = 0.22f)
                    } else {
                        Color.Transparent
                    }
                    val iconTint = when {
                        hasError -> colors.danger
                        selected -> colors.accent
                        else -> colors.secondaryText
                    }
                    val labelColor = when {
                        hasError -> colors.danger
                        selected -> colors.text
                        else -> colors.secondaryText
                    }
                    val indicatorColor = when {
                        !selected -> Color.Transparent
                        hasError -> colors.danger
                        else -> colors.accent
                    }

                    Column(
                        modifier = Modifier
                            .widthIn(min = minSlotWidth)
                            .defaultMinSize(minHeight = 64.dp)
                            .bringIntoViewRequester(bringIntoViewRequester)
                            .selectable(
                                selected = selected,
                                onClick = { onSelectSection(section) },
                                role = Role.Tab
                            )
                            .padding(top = 6.dp)
                            .testTag("editor_tab_${section.name.lowercase()}"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(horizontal = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(56.dp)
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(15.dp))
                                    .background(pillColor)
                                    .testTag("editor_tab_pill_${section.name.lowercase()}"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(id = iconRes),
                                    contentDescription = null,
                                    tint = iconTint,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Text(
                                text = stringResource(labelRes),
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                color = labelColor,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .width(64.dp)
                                .height(3.dp)
                                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                                .background(indicatorColor)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Deducts any vertical shrink already applied to the Activity root window by OEM/API-29
 * `adjustResize` handling from [desiredBottomPx], preventing the ~2x white keyboard void.
 */
internal fun computeAdjustedImeBottomPaddingPx(
    desiredBottomPx: Int,
    unshrunkRootHeightPx: Int,
    currentRootHeightPx: Int
): Int {
    val alreadyShrunkPx = if (unshrunkRootHeightPx > 0 && currentRootHeightPx > 0) {
        (unshrunkRootHeightPx - currentRootHeightPx).coerceAtLeast(0)
    } else {
        0
    }
    return (desiredBottomPx - alreadyShrunkPx).coerceAtLeast(0)
}

private val BRAILLE_SPINNER_FRAMES = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")

@Composable
private fun TerminalUnsavedSpinner(
    color: Color,
    modifier: Modifier = Modifier
) {
    var frameIndex by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(90L)
            frameIndex = (frameIndex + 1) % BRAILLE_SPINNER_FRAMES.size
        }
    }
    Text(
        text = BRAILLE_SPINNER_FRAMES[frameIndex],
        style = MaterialTheme.typography.labelMedium.copy(
            fontFamily = FontFamily.Monospace
        ),
        color = color,
        maxLines = 1,
        softWrap = false,
        modifier = modifier.testTag("editor_unsaved_spinner")
    )
}
