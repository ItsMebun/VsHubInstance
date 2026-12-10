package com.example

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-screen Extensions Manager with two tabs (Installed, Browse) and an Extension Detail view.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionsManagerScreen(
    state: HubViewModel.EditorUiState,
    onBack: () -> Unit,
    onSelectTab: (HubViewModel.ExtensionsManagerTab) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onRetryBrowse: () -> Unit,
    onLoadMoreBrowse: () -> Unit,
    onInstallSearchResult: (OpenVsxSearchResult) -> Unit,
    onAddManualExtension: () -> Unit,
    onToggleExtensionEnabled: (String, Boolean) -> Unit,
    onRequestDeleteExtension: (SelectedExtension) -> Unit,
    onConfirmDeleteExtension: () -> Unit,
    onDismissDeleteExtension: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onCloseDetail: () -> Unit,
    onRetryDetail: () -> Unit,
    onCheckForUpdate: (String) -> Unit,
    onApplyUpdate: (OpenVsxSearchResult) -> Unit,
    onLoadIcon: (String?, (ByteArray?) -> Unit) -> Unit,
    onReinstallCompatible: (String) -> Unit = {},
    isTargetRunning: Boolean = false,
    rootWidthPx: Int = 0,
    rootHeightPx: Int = 0,
    unshrunkRootHeightByWidth: Map<Int, Int> = emptyMap()
) {
    if (state.detailExtensionId != null) {
        BackHandler { onCloseDetail() }
        ExtensionDetailScreen(
            state = state,
            isTargetRunning = isTargetRunning,
            onBack = onCloseDetail,
            onRetry = onRetryDetail,
            onCheckForUpdate = { onCheckForUpdate(state.detailExtensionId) },
            onApplyUpdate = onApplyUpdate,
            onInstall = { meta -> onInstallSearchResult(meta) },
            onToggleEnabled = { enabled -> onToggleExtensionEnabled(state.detailExtensionId, enabled) },
            onReinstallCompatible = { onReinstallCompatible(state.detailExtensionId) },
            onLoadIcon = onLoadIcon
        )
        return
    }

    BackHandler { onBack() }
    val colors = HubTokens.colors
    val density = LocalDensity.current
    val hostView = LocalView.current
    var localRootWidthPx by remember(hostView) { mutableIntStateOf(hostView.width) }
    var localRootHeightPx by remember(hostView) { mutableIntStateOf(hostView.height) }
    val localUnshrunkMap = remember(hostView) { mutableStateMapOf<Int, Int>() }

    if (rootWidthPx <= 0 || rootHeightPx <= 0) {
        DisposableEffect(hostView) {
            localRootWidthPx = hostView.width
            localRootHeightPx = hostView.height
            val listener = android.view.View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width != localRootWidthPx) localRootWidthPx = v.width
                if (v.height != localRootHeightPx) localRootHeightPx = v.height
            }
            hostView.addOnLayoutChangeListener(listener)
            onDispose { hostView.removeOnLayoutChangeListener(listener) }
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
    val neededBottomPx = computeAdjustedImeBottomPaddingPx(
        desiredBottomPx = desiredBottomPx,
        unshrunkRootHeightPx = recordedUnshrunkPx,
        currentRootHeightPx = effectiveHeightPx
    )
    val neededBottomDp = with(density) { neededBottomPx.toDp() }

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing
            .exclude(WindowInsets.ime)
            .exclude(WindowInsets.navigationBars),
        topBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                TopAppBar(
                    title = {
                        Text(
                            text = stringResource(R.string.ext_mgr_title),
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
                                .testTag("ext_mgr_back_button")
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
                TabRow(
                    selectedTabIndex = state.extensionsManagerTab.ordinal,
                    containerColor = colors.background,
                    contentColor = colors.accent,
                    indicator = { tabPositions ->
                        TabRowDefaults.SecondaryIndicator(
                            modifier = Modifier.tabIndicatorOffset(tabPositions[state.extensionsManagerTab.ordinal]),
                            color = colors.accent
                        )
                    },
                    divider = { HorizontalDivider(thickness = 1.dp, color = colors.outline) }
                ) {
                    Tab(
                        selected = state.extensionsManagerTab == HubViewModel.ExtensionsManagerTab.INSTALLED,
                        onClick = { onSelectTab(HubViewModel.ExtensionsManagerTab.INSTALLED) },
                        modifier = Modifier.testTag("ext_mgr_tab_installed"),
                        text = {
                            val count = state.selectedExtensions.size
                            Text(
                                text = "${stringResource(R.string.ext_mgr_tab_installed)} ($count)",
                                color = if (state.extensionsManagerTab == HubViewModel.ExtensionsManagerTab.INSTALLED) {
                                    colors.accent
                                } else {
                                    colors.secondaryText
                                }
                            )
                        }
                    )
                    Tab(
                        selected = state.extensionsManagerTab == HubViewModel.ExtensionsManagerTab.BROWSE,
                        onClick = { onSelectTab(HubViewModel.ExtensionsManagerTab.BROWSE) },
                        modifier = Modifier.testTag("ext_mgr_tab_browse"),
                        text = {
                            Text(
                                text = stringResource(R.string.ext_mgr_tab_browse),
                                color = if (state.extensionsManagerTab == HubViewModel.ExtensionsManagerTab.BROWSE) {
                                    colors.accent
                                } else {
                                    colors.secondaryText
                                }
                            )
                        }
                    )
                }
                if (isTargetRunning && state.hasTrustOrExtensionChanges()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.tonalContainer,
                            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .widthIn(max = 640.dp)
                                .fillMaxWidth()
                                .testTag("ext_mgr_reload_required_banner")
                        ) {
                            Text(
                                text = stringResource(R.string.ext_mgr_reload_required_banner),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        val extraBottomDp = (neededBottomDp - innerPadding.calculateBottomPadding()).coerceAtLeast(0.dp)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .padding(bottom = extraBottomDp),
            contentAlignment = Alignment.TopCenter
        ) {
            when (state.extensionsManagerTab) {
                HubViewModel.ExtensionsManagerTab.INSTALLED -> {
                    InstalledExtensionsTab(
                        state = state,
                        onToggleEnabled = onToggleExtensionEnabled,
                        onRequestDelete = onRequestDeleteExtension,
                        onOpenDetail = onOpenDetail,
                        onReinstallCompatible = onReinstallCompatible,
                        onLoadIcon = onLoadIcon
                    )
                }
                HubViewModel.ExtensionsManagerTab.BROWSE -> {
                    BrowseExtensionsTab(
                        state = state,
                        onSearchQueryChanged = onSearchQueryChanged,
                        onRetry = onRetryBrowse,
                        onLoadMore = onLoadMoreBrowse,
                        onInstall = onInstallSearchResult,
                        onAddManual = onAddManualExtension,
                        onOpenDetail = onOpenDetail,
                        onLoadIcon = onLoadIcon
                    )
                }
            }
        }
    }

    val deleteTarget = state.pendingDeleteExtension
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = onDismissDeleteExtension,
            modifier = Modifier.testTag("ext_mgr_delete_dialog"),
            shape = RoundedCornerShape(12.dp),
            containerColor = colors.surface,
            titleContentColor = colors.text,
            textContentColor = colors.secondaryText,
            title = { Text(stringResource(R.string.ext_mgr_delete_title)) },
            text = {
                Text(stringResource(R.string.ext_mgr_delete_message, deleteTarget.name))
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirmDeleteExtension,
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("ext_mgr_delete_confirm_button")
                ) {
                    Text(stringResource(R.string.ext_mgr_delete_confirm), color = colors.danger)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissDeleteExtension,
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("ext_mgr_delete_cancel_button")
                ) {
                    Text(stringResource(R.string.hub_action_cancel), color = colors.text)
                }
            }
        )
    }
}

@Composable
private fun InstalledExtensionsTab(
    state: HubViewModel.EditorUiState,
    onToggleEnabled: (String, Boolean) -> Unit,
    onRequestDelete: (SelectedExtension) -> Unit,
    onOpenDetail: (String) -> Unit,
    onReinstallCompatible: (String) -> Unit,
    onLoadIcon: (String?, (ByteArray?) -> Unit) -> Unit
) {
    val colors = HubTokens.colors
    val diskByLower = remember(state.diskExtensions) {
        state.diskExtensions.associateBy { ExtensionSyncManager.baseIdLower(it.id) }
    }

    if (state.selectedExtensions.isEmpty()) {
        Box(
            modifier = Modifier
                .widthIn(max = 640.dp)
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.ext_mgr_installed_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.secondaryText,
                modifier = Modifier.testTag("ext_mgr_installed_empty")
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier
            .widthIn(max = 640.dp)
            .fillMaxSize()
            .testTag("ext_mgr_installed_list"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(
            items = state.selectedExtensions,
            key = { ExtensionSyncManager.baseIdLower(it.id) }
        ) { ext ->
            val baseLower = ExtensionSyncManager.baseIdLower(ext.id)
            val baseTagId = ext.id.substringBefore('@')
            val disk = diskByLower[baseLower]
            val publisher = disk?.publisher ?: ext.id.substringBefore('.', "")
            val displayName = disk?.displayName ?: ext.name
            val version = disk?.version?.ifBlank { ext.version } ?: ext.version
            val sizeBytes = disk?.sizeBytes ?: ext.sizeBytes
            val effectivePlatform = OpenVsxClient.normalizeTargetPlatform(
                ext.targetPlatform ?: disk?.targetPlatform
            )
            val compat = disk?.compatibility
            val isUnsupported = (compat?.hasUnsupportedNativeBinary == true) ||
                OpenVsxClient.isUnsupportedTargetPlatform(disk?.targetPlatform ?: ext.targetPlatform)
            val isReinstalling = baseLower in state.reinstallingExtensionIds
            val reinstallError = state.reinstallErrors[baseLower]
            val isSuppressed = baseLower in state.suppressedReinstallKeys
            val reinstallCandidate = state.reinstallCandidates[baseLower]
            val statusSuffix = when {
                isReinstalling -> " \u00B7 Reinstalling"
                (ext.isInstalled || disk != null) && !ext.forceReinstall -> ""
                else -> " \u00B7 Queued"
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.surface,
                border = BorderStroke(
                    1.dp,
                    if (isUnsupported && !ext.forceReinstall && !isReinstalling) {
                        colors.danger.copy(alpha = 0.55f)
                    } else {
                        colors.outline
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenDetail(ext.id) }
                    .testTag("ext_mgr_installed_card_$baseTagId")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ExtensionIconBox(
                            localIconFile = disk?.localIconFile,
                            iconUrl = null,
                            onLoadIcon = onLoadIcon
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (ext.enabled) colors.text else colors.secondaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val metaLine = buildString {
                                if (publisher.isNotBlank()) append(publisher)
                                if (version.isNotBlank()) {
                                    if (isNotEmpty()) append(" \u00B7 ")
                                    append("v$version")
                                }
                                if (effectivePlatform != null) {
                                    if (isNotEmpty()) append(" \u00B7 ")
                                    append(effectivePlatform)
                                }
                                if (sizeBytes != null && sizeBytes > 0L) {
                                    if (isNotEmpty()) append(" \u00B7 ")
                                    append(OpenVsxClient.formatSize(sizeBytes))
                                }
                                if (statusSuffix.isNotEmpty()) append(statusSuffix)
                            }
                            Text(
                                text = metaLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.secondaryText,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Switch(
                            checked = ext.enabled,
                            onCheckedChange = { checked -> onToggleEnabled(ext.id, checked) },
                            enabled = !isReinstalling,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = colors.onAccent,
                                checkedTrackColor = colors.accent,
                                uncheckedThumbColor = colors.secondaryText,
                                uncheckedTrackColor = colors.field
                            ),
                            modifier = Modifier.testTag("ext_mgr_switch_$baseTagId")
                        )

                        IconButton(
                            onClick = { onRequestDelete(ext) },
                            enabled = !isReinstalling,
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("ext_mgr_delete_$baseTagId")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Delete,
                                contentDescription = stringResource(R.string.ext_mgr_delete_cd, displayName),
                                tint = colors.danger
                            )
                        }
                    }

                    if (isUnsupported || ext.forceReinstall || isReinstalling || reinstallError != null) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (isUnsupported && !ext.forceReinstall && !isReinstalling) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.danger.copy(alpha = 0.14f),
                                    border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.5f)),
                                    modifier = Modifier.testTag("ext_mgr_unsupported_badge_$baseTagId")
                                ) {
                                    Text(
                                        text = stringResource(R.string.ext_compat_badge_unsupported),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.danger,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                                val reasonText = compat?.primaryIssue?.reason
                                if (!reasonText.isNullOrBlank()) {
                                    Text(
                                        text = "${compat.primaryIssue!!.relativePath}: $reasonText",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.secondaryText,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (isReinstalling) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.testTag("ext_mgr_reinstalling_$baseTagId")
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = colors.accent
                                    )
                                    Text(
                                        text = stringResource(R.string.ext_compat_reinstalling),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.accent
                                    )
                                }
                            } else if (ext.forceReinstall) {
                                Text(
                                    text = stringResource(
                                        R.string.ext_compat_reinstall_queued,
                                        ext.targetPlatform ?: OpenVsxClient.TARGET_PLATFORM_UNIVERSAL
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.accent,
                                    modifier = Modifier.testTag("ext_mgr_reinstall_queued_$baseTagId")
                                )
                            } else if (isUnsupported && !isSuppressed && reinstallCandidate != null) {
                                FilledTonalButton(
                                    onClick = { onReinstallCompatible(ext.id) },
                                    shape = RoundedCornerShape(20.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = colors.tonalContainer,
                                        contentColor = colors.accent
                                    ),
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                        .testTag("ext_mgr_reinstall_button_$baseTagId")
                                ) {
                                    Text(stringResource(R.string.ext_compat_reinstall_button))
                                }
                            }
                            if (reinstallError != null) {
                                Text(
                                    text = reinstallError,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.danger,
                                    modifier = Modifier.testTag("ext_mgr_reinstall_error_$baseTagId")
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowseExtensionsTab(
    state: HubViewModel.EditorUiState,
    onSearchQueryChanged: (String) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onInstall: (OpenVsxSearchResult) -> Unit,
    onAddManual: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onLoadIcon: (String?, (ByteArray?) -> Unit) -> Unit
) {
    val colors = HubTokens.colors
    val selectedKeys = remember(state.selectedExtensions) {
        state.selectedExtensions.associateBy { ExtensionSyncManager.baseIdLower(it.id) }
    }

    Column(
        modifier = Modifier
            .widthIn(max = 640.dp)
            .fillMaxSize()
    ) {
        // Pinned search input at top of Browse tab (results fill the entire screen below it)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top
        ) {
            TextField(
                value = state.extensionSearchQuery,
                onValueChange = onSearchQueryChanged,
                label = { Text(stringResource(R.string.hub_editor_extensions_search_label)) },
                placeholder = { Text(stringResource(R.string.ext_mgr_browse_hint)) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = colors.field,
                    unfocusedContainerColor = colors.field,
                    focusedTextColor = colors.text,
                    unfocusedTextColor = colors.text,
                    cursorColor = colors.accent,
                    focusedLabelColor = colors.accent,
                    unfocusedLabelColor = colors.secondaryText,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent
                ),
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = colors.secondaryText
                    )
                },
                trailingIcon = if (state.extensionSearchQuery.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { onSearchQueryChanged("") },
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("editor_extensions_search_clear")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.hub_editor_extensions_search_clear_cd),
                                tint = colors.secondaryText
                            )
                        }
                    }
                } else null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    if (state.extensionSearchUnavailable) onAddManual()
                }),
                isError = state.extensionManualError != null,
                supportingText = if (state.extensionManualError != null) {
                    { Text(state.extensionManualError, color = colors.danger) }
                } else null,
                modifier = Modifier
                    .weight(1f)
                    .testTag("editor_extensions_search_input")
            )

            if (state.extensionSearchUnavailable && OpenVsxClient.isValidExtensionId(state.extensionSearchQuery)) {
                FilledTonalButton(
                    onClick = onAddManual,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("editor_extensions_manual_add_button")
                ) {
                    Text(stringResource(R.string.hub_editor_extensions_manual_add))
                }
            }
        }

        if (state.browseErrorMessage != null && state.extensionSearchResults.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.surface,
                border = BorderStroke(1.dp, colors.outline),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .testTag("ext_mgr_browse_error_banner")
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = state.browseErrorMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.danger
                    )
                    Button(
                        onClick = onRetry,
                        shape = RoundedCornerShape(20.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent
                        ),
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .testTag("ext_mgr_browse_retry_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ext_mgr_retry))
                    }
                }
            }
        }

        if (state.isSearchingExtensions && state.extensionSearchResults.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = colors.accent)
            }
            return
        }

        val queryTrimmed = state.extensionSearchQuery.trim()
        if (queryTrimmed.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.ext_mgr_browse_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.secondaryText
                )
            }
            return
        }

        if (state.extensionSearchResults.isEmpty() && state.browseErrorMessage == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.ext_mgr_browse_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.secondaryText
                )
            }
            return
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("editor_extensions_results_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(
                items = state.extensionSearchResults,
                key = { it.id.lowercase() }
            ) { result ->
                val selectedMatch = selectedKeys[ExtensionSyncManager.baseIdLower(result.id)]
                BrowseResultCard(
                    result = result,
                    selectedMatch = selectedMatch,
                    onClick = { onOpenDetail(result.id) },
                    onInstall = { onInstall(result) },
                    onLoadIcon = onLoadIcon
                )
            }

            if (state.browseErrorMessage != null && state.extensionSearchResults.isNotEmpty()) {
                item(key = "browse_page_error") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = state.browseErrorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.danger,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onLoadMore) {
                            Text(stringResource(R.string.ext_mgr_retry), color = colors.accent)
                        }
                    }
                }
            } else if (state.extensionSearchResults.size < state.browseTotalSize) {
                item(key = "browse_load_more") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (state.isLoadingMoreBrowse) {
                            CircularProgressIndicator(
                                color = colors.accent,
                                modifier = Modifier.size(28.dp)
                            )
                        } else {
                            FilledTonalButton(
                                onClick = onLoadMore,
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .testTag("ext_mgr_load_more_button")
                            ) {
                                Text(stringResource(R.string.ext_mgr_load_more))
                            }
                        }
                    }
                }
            }
            item(key = "browse_bottom_spacer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun BrowseResultCard(
    result: OpenVsxSearchResult,
    selectedMatch: SelectedExtension?,
    onClick: () -> Unit,
    onInstall: () -> Unit,
    onLoadIcon: (String?, (ByteArray?) -> Unit) -> Unit
) {
    val colors = HubTokens.colors
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outline),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("editor_ext_result_${result.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ExtensionIconBox(
                localIconFile = null,
                iconUrl = result.iconUrl,
                onLoadIcon = onLoadIcon
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = result.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = result.namespace,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val downloads = OpenVsxClient.formatDownloadCount(result.downloadCount)
                    Text(
                        text = "$downloads installs",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.secondaryText
                    )
                    val ratingStr = OpenVsxClient.formatRating(result.averageRating)
                    if (ratingStr != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Star,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = ratingStr,
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.secondaryText
                            )
                        }
                    }
                    if (result.sizeBytes != null && result.sizeBytes > 0L) {
                        Text(
                            text = OpenVsxClient.formatSize(result.sizeBytes),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.secondaryText
                        )
                    }
                }
                if (OpenVsxClient.isUnsupportedTargetPlatform(result.targetPlatform)) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.danger.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.5f)),
                        modifier = Modifier.testTag("ext_browse_unsupported_badge_${result.id}")
                    ) {
                        Text(
                            text = "${stringResource(R.string.ext_compat_badge_unsupported)} (${result.targetPlatform})",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.danger,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            if (selectedMatch != null) {
                FilledTonalButton(
                    onClick = onClick,
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.tonalContainer,
                        contentColor = colors.accent
                    ),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("ext_mgr_status_${result.id}")
                ) {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (selectedMatch.isInstalled) {
                            stringResource(R.string.hub_editor_extensions_installed)
                        } else {
                            stringResource(R.string.ext_mgr_queued)
                        }
                    )
                }
            } else {
                Button(
                    onClick = onInstall,
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent
                    ),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("ext_mgr_install_${result.id}")
                ) {
                    Text(stringResource(R.string.ext_mgr_install))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExtensionDetailScreen(
    state: HubViewModel.EditorUiState,
    isTargetRunning: Boolean = false,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onCheckForUpdate: () -> Unit,
    onApplyUpdate: (OpenVsxSearchResult) -> Unit,
    onInstall: (OpenVsxSearchResult) -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onReinstallCompatible: () -> Unit = {},
    onLoadIcon: (String?, (ByteArray?) -> Unit) -> Unit
) {
    val colors = HubTokens.colors
    val context = LocalContext.current
    val extId = state.detailExtensionId.orEmpty()
    val baseLower = ExtensionSyncManager.baseIdLower(extId)
    val selectedMatch = state.selectedExtensions.firstOrNull {
        ExtensionSyncManager.baseIdLower(it.id) == baseLower
    }
    val disk = state.detailDiskExtension
    val meta = state.detailMetadata

    val displayName = disk?.displayName ?: meta?.displayName ?: selectedMatch?.name ?: extId
    val publisher = disk?.publisher ?: meta?.namespace ?: extId.substringBefore('.', "")
    val version = disk?.version?.ifBlank { meta?.version ?: selectedMatch?.version.orEmpty() }
        ?: meta?.version?.ifBlank { selectedMatch?.version.orEmpty() }
        ?: selectedMatch?.version.orEmpty()
    val license = disk?.license ?: meta?.license ?: stringResource(R.string.ext_detail_license_unknown)
    val sizeBytes = disk?.sizeBytes ?: meta?.sizeBytes ?: selectedMatch?.sizeBytes
    val repoUrl = disk?.repositoryUrl ?: meta?.repositoryUrl ?: meta?.homepageUrl
    val readme = state.detailReadmeText
    val compat = disk?.compatibility
    val effectivePlatform = OpenVsxClient.normalizeTargetPlatform(
        disk?.targetPlatform ?: selectedMatch?.targetPlatform ?: meta?.targetPlatform
    )
    val reinstallCandidate = state.reinstallCandidates[baseLower]
    val isReinstalling = baseLower in state.reinstallingExtensionIds
    val reinstallError = state.reinstallErrors[baseLower]
    val isSuppressed = baseLower in state.suppressedReinstallKeys

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing
            .exclude(WindowInsets.ime)
            .exclude(WindowInsets.navigationBars),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = displayName,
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
                            .testTag("ext_detail_back_button")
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
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (isTargetRunning && state.hasTrustOrExtensionChanges()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.tonalContainer,
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ext_mgr_reload_required_banner")
                    ) {
                        Text(
                            text = stringResource(R.string.ext_mgr_reload_required_banner),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.accent,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.surface,
                    border = BorderStroke(1.dp, colors.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            ExtensionIconBox(
                                localIconFile = disk?.localIconFile,
                                iconUrl = meta?.iconUrl,
                                sizeDp = 48,
                                onLoadIcon = onLoadIcon
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colors.text
                                )
                                Text(
                                    text = "$publisher \u00B7 $extId",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.secondaryText
                                )
                            }
                        }

                        val metaSummary = buildString {
                            if (version.isNotBlank()) append("Version $version")
                            if (isNotEmpty()) append(" \u00B7 ")
                            append("License: $license")
                            if (sizeBytes != null && sizeBytes > 0L) {
                                append(" \u00B7 ${OpenVsxClient.formatSize(sizeBytes)}")
                            }
                        }
                        Text(
                            text = metaSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryText,
                            modifier = Modifier.testTag("ext_detail_meta")
                        )

                        if (!repoUrl.isNullOrBlank()) {
                            Text(
                                text = "${stringResource(R.string.ext_detail_repository)}: $repoUrl",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .clickable {
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(repoUrl)))
                                        }
                                    }
                                    .testTag("ext_detail_repo_link")
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (selectedMatch == null && meta != null) {
                                Button(
                                    onClick = { onInstall(meta) },
                                    shape = RoundedCornerShape(20.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.accent,
                                        contentColor = colors.onAccent
                                    ),
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                        .testTag("ext_detail_install_button")
                                ) {
                                    Text(stringResource(R.string.ext_mgr_install))
                                }
                            } else if (selectedMatch != null) {
                                Text(
                                    text = if (selectedMatch.enabled) "Enabled" else "Disabled",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.text
                                )
                                Switch(
                                    checked = selectedMatch.enabled,
                                    onCheckedChange = onToggleEnabled,
                                    enabled = !isReinstalling,
                                    modifier = Modifier.testTag("ext_detail_enable_switch")
                                )
                            }

                            Spacer(modifier = Modifier.weight(1f))

                            if (selectedMatch != null || disk != null) {
                                val updateRemote = state.detailUpdateResult
                                if (updateRemote != null) {
                                    Button(
                                        onClick = { onApplyUpdate(updateRemote) },
                                        shape = RoundedCornerShape(20.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accent,
                                            contentColor = colors.onAccent
                                        ),
                                        modifier = Modifier
                                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                            .testTag("ext_detail_apply_update_button")
                                    ) {
                                        Text(stringResource(R.string.ext_detail_update_to, updateRemote.version))
                                    }
                                } else {
                                    FilledTonalButton(
                                        onClick = onCheckForUpdate,
                                        enabled = !state.isCheckingUpdate,
                                        shape = RoundedCornerShape(20.dp),
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = colors.tonalContainer,
                                            contentColor = colors.text
                                        ),
                                        modifier = Modifier
                                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                            .testTag("ext_detail_check_update_button")
                                    ) {
                                        Text(
                                            when {
                                                state.isCheckingUpdate -> stringResource(R.string.ext_detail_checking_update)
                                                state.detailUpdateChecked -> stringResource(
                                                    R.string.ext_detail_up_to_date,
                                                    version.ifBlank { "latest" }
                                                )
                                                else -> stringResource(R.string.ext_detail_check_update)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        if (state.detailUpdateError != null) {
                            Text(
                                text = state.detailUpdateError,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.danger
                            )
                        }
                    }
                }

                if (meta != null && OpenVsxClient.isUnsupportedTargetPlatform(meta.targetPlatform) && selectedMatch == null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.danger.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.5f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ext_detail_browse_warning")
                    ) {
                        Text(
                            text = stringResource(
                                R.string.ext_compat_browse_warning,
                                meta.targetPlatform ?: "unsupported"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.danger,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }

                if (disk != null || compat != null || effectivePlatform != null) {
                    val isUnsupported = (compat?.hasUnsupportedNativeBinary == true) ||
                        OpenVsxClient.isUnsupportedTargetPlatform(effectivePlatform)
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surface,
                        border = BorderStroke(
                            1.dp,
                            if (isUnsupported && !isReinstalling && selectedMatch?.forceReinstall != true) {
                                colors.danger.copy(alpha = 0.55f)
                            } else {
                                colors.outline
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ext_detail_compat_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.ext_compat_card_title),
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.text
                                )
                                if (isUnsupported && !isReinstalling && selectedMatch?.forceReinstall != true) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = colors.danger.copy(alpha = 0.14f),
                                        border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.5f)),
                                        modifier = Modifier.testTag("ext_detail_unsupported_badge")
                                    ) {
                                        Text(
                                            text = stringResource(R.string.ext_compat_badge_unsupported),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.danger,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                            if (effectivePlatform != null) {
                                Text(
                                    text = "Target platform: $effectivePlatform",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (OpenVsxClient.isUnsupportedTargetPlatform(effectivePlatform)) {
                                        colors.danger
                                    } else {
                                        colors.secondaryText
                                    }
                                )
                            }
                            if (compat != null) {
                                if (compat.binaries.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.ext_compat_no_binaries),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.secondaryText
                                    )
                                } else {
                                    if (!isUnsupported) {
                                        Text(
                                            text = stringResource(R.string.ext_compat_all_supported),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.accent
                                        )
                                    }
                                    for (bin in compat.binaries.take(8)) {
                                        val glibcNote = bin.requiredGlibcVersion?.let { " (glibc $it)" }.orEmpty()
                                        val detailLine = buildString {
                                            append("${bin.relativePath}: ${bin.arch} \u00B7 ${bin.libc.label}$glibcNote")
                                            if (!bin.isSupported && !bin.reason.isNullOrBlank()) {
                                                append(" \u2014 ${bin.reason}")
                                            }
                                        }
                                        Text(
                                            text = detailLine,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (bin.isSupported) colors.secondaryText else colors.danger
                                        )
                                    }
                                }
                            }
                            if (isReinstalling) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.testTag("ext_detail_reinstalling")
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = colors.accent
                                    )
                                    Text(
                                        text = stringResource(R.string.ext_compat_reinstalling),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.accent
                                    )
                                }
                            } else if (selectedMatch?.forceReinstall == true) {
                                Text(
                                    text = stringResource(
                                        R.string.ext_compat_reinstall_queued,
                                        selectedMatch.targetPlatform ?: OpenVsxClient.TARGET_PLATFORM_UNIVERSAL
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.accent,
                                    modifier = Modifier.testTag("ext_detail_reinstall_queued")
                                )
                            } else if (isUnsupported && !isSuppressed && reinstallCandidate != null) {
                                Text(
                                    text = stringResource(
                                        R.string.ext_compat_migration_available,
                                        reinstallCandidate.version,
                                        reinstallCandidate.targetPlatform ?: OpenVsxClient.TARGET_PLATFORM_UNIVERSAL
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.accent
                                )
                                Button(
                                    onClick = onReinstallCompatible,
                                    shape = RoundedCornerShape(20.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.accent,
                                        contentColor = colors.onAccent
                                    ),
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                        .testTag("ext_detail_reinstall_button")
                                ) {
                                    Text(stringResource(R.string.ext_compat_reinstall_button))
                                }
                            }
                            if (reinstallError != null) {
                                Text(
                                    text = reinstallError,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.danger,
                                    modifier = Modifier.testTag("ext_detail_reinstall_error")
                                )
                            }
                            Text(
                                text = stringResource(R.string.ext_compat_supported_targets),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.secondaryText
                            )
                        }
                    }
                }

                if (state.detailErrorMessage != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.outline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = state.detailErrorMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.danger
                            )
                            TextButton(onClick = onRetry) {
                                Text(stringResource(R.string.ext_mgr_retry), color = colors.accent)
                            }
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.surface,
                    border = BorderStroke(1.dp, colors.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "README",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.text
                        )
                        HorizontalDivider(thickness = 1.dp, color = colors.outline)
                        when {
                            state.isDetailLoading && readme.isNullOrBlank() -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 24.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(color = colors.accent)
                                }
                            }
                            !readme.isNullOrBlank() -> {
                                MarkdownText(
                                    markdown = readme,
                                    modifier = Modifier.testTag("ext_detail_readme_content")
                                )
                            }
                            else -> {
                                Text(
                                    text = stringResource(R.string.ext_detail_readme_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.secondaryText,
                                    modifier = Modifier.testTag("ext_detail_readme_empty")
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExtensionIconBox(
    localIconFile: File?,
    iconUrl: String?,
    sizeDp: Int = 36,
    onLoadIcon: (String?, (ByteArray?) -> Unit) -> Unit
) {
    val colors = HubTokens.colors
    val density = LocalDensity.current
    val targetPx = with(density) { sizeDp.dp.roundToPx() }.coerceAtLeast(36).coerceAtMost(256)
    var iconBitmap by remember(localIconFile?.absolutePath, iconUrl) {
        mutableStateOf<ImageBitmap?>(null)
    }

    var pendingRemoteBytes by remember(localIconFile?.absolutePath, iconUrl) {
        mutableStateOf<ByteArray?>(null)
    }

    LaunchedEffect(localIconFile?.absolutePath, iconUrl, targetPx) {
        iconBitmap = null
        pendingRemoteBytes = null
        if (localIconFile != null) {
            val decoded = withContext(Dispatchers.IO) {
                if (!localIconFile.exists() || !localIconFile.isFile || localIconFile.length() > 2L * 1024L * 1024L) {
                    null
                } else {
                    decodeSampledBitmapFromBytes(
                        runCatching { localIconFile.readBytes() }.getOrNull(),
                        targetPx
                    )
                }
            }
            if (decoded != null) {
                iconBitmap = decoded
                return@LaunchedEffect
            }
        }
        if (!iconUrl.isNullOrBlank()) {
            onLoadIcon(iconUrl) { bytes ->
                if (bytes != null && bytes.size <= 2 * 1024 * 1024) {
                    pendingRemoteBytes = bytes
                }
            }
        }
    }

    LaunchedEffect(pendingRemoteBytes, targetPx) {
        val bytes = pendingRemoteBytes ?: return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            decodeSampledBitmapFromBytes(bytes, targetPx)
        }
        if (decoded != null) {
            iconBitmap = decoded
        }
    }

    val loaded = iconBitmap
    if (loaded != null) {
        Image(
            bitmap = loaded,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(RoundedCornerShape(8.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.tonalContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.Build,
                contentDescription = null,
                tint = colors.secondaryText,
                modifier = Modifier.size((sizeDp * 0.55f).dp)
            )
        }
    }
}

private fun decodeSampledBitmapFromBytes(bytes: ByteArray?, targetSizePx: Int): ImageBitmap? {
    if (bytes == null || bytes.isEmpty()) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sampleSize = 1
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxDim > targetSizePx) {
            while ((maxDim / (sampleSize * 2)) >= targetSizePx) {
                sampleSize *= 2
            }
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }.getOrNull()
}
