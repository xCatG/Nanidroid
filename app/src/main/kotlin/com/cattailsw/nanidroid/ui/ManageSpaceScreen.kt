package com.cattailsw.nanidroid.ui

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.cattailsw.nanidroid.R
import com.cattailsw.nanidroid.space.InstalledGhostSpace
import com.cattailsw.nanidroid.space.ManageSpaceAction
import com.cattailsw.nanidroid.space.ManageSpaceState
import com.cattailsw.nanidroid.space.SpaceMessage
import com.cattailsw.nanidroid.space.SpaceOperation
import com.cattailsw.nanidroid.space.canMutate

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun ManageSpaceScreen(
    state: ManageSpaceState,
    importInterrupted: Boolean = false,
    onAction: (ManageSpaceAction) -> Unit = {},
    onDismissInterrupted: () -> Unit = {},
    onNavigateUp: () -> Unit = {}
) {
    val view = LocalView.current
    val context = LocalContext.current
    val isImporting = state.operation is SpaceOperation.Importing
    DisposableEffect(view, isImporting) {
        view.keepScreenOn = isImporting
        onDispose { view.keepScreenOn = false }
    }

    val canAct = state.canMutate
    val canUseRootActions = canAct && state.confirmingRemoval == null && !state.confirmingClearAllData
    val backLabel = stringResource(R.string.manage_space_back)
    val totalBytes = state.ghosts.sumOf { it.bytes }
    val anyPartial = state.ghosts.any { it.partialMeasurement }
    val totalSizeText = formatGhostSize(context, totalBytes, anyPartial)

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("manage-space-screen"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.manage_space_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateUp,
                        modifier = Modifier
                            .semantics { contentDescription = backLabel }
                            .testTag("manage-space-back")
                    ) {
                        BackArrowIcon()
                    }
                },
                actions = {
                    TextButton(
                        onClick = { onAction(ManageSpaceAction.Refresh) },
                        enabled = canUseRootActions,
                        modifier = Modifier.testTag("manage-space-refresh")
                    ) {
                        Text(stringResource(R.string.manage_space_refresh))
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .testTag("manage-space-list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "header") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.manage_space_total_usage, totalSizeText),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.testTag("manage-space-total-usage")
                    )
                    when (val operation = state.operation) {
                        SpaceOperation.Importing -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.manage_space_importing),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(
                                    onClick = { onAction(ManageSpaceAction.CancelImport) },
                                    modifier = Modifier.testTag("manage-space-cancel-import")
                                ) {
                                    Text(stringResource(R.string.manage_space_cancel_import))
                                }
                            }
                        }
                        SpaceOperation.ForeignImport -> {
                            Text(
                                text = stringResource(R.string.manage_space_busy_other_screen),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("manage-space-foreign-busy")
                            )
                        }
                        is SpaceOperation.Removing -> {
                            val targetName = state.ghosts
                                .firstOrNull { it.directoryId == operation.directoryId }
                                ?.displayName ?: operation.directoryId
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(
                                text = stringResource(R.string.manage_space_removing, targetName),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.testTag("manage-space-removing")
                            )
                        }
                        SpaceOperation.Idle, SpaceOperation.Picking -> {
                            Button(
                                onClick = { onAction(ManageSpaceAction.StartImport) },
                                enabled = canUseRootActions && state.importPickerAvailable,
                                modifier = Modifier.testTag("manage-space-import")
                            ) {
                                Text(stringResource(R.string.manage_space_import_nar))
                            }
                        }
                    }
                }
            }

            val activeMessage = state.message
            if (activeMessage != null || importInterrupted) {
                item(key = "message") {
                    val isError = activeMessage is SpaceMessage.ScanFailed ||
                        activeMessage is SpaceMessage.ImportFailed ||
                        activeMessage is SpaceMessage.ImportInterrupted ||
                        activeMessage is SpaceMessage.ImportRefused ||
                        activeMessage is SpaceMessage.RemovalFailed ||
                        activeMessage is SpaceMessage.RemovalChanged ||
                        activeMessage is SpaceMessage.RemovalBlockedQuarantined ||
                        activeMessage is SpaceMessage.ClearAllDataFailed ||
                        (activeMessage == null && importInterrupted)
                    val messageText = if (activeMessage != null) {
                        resolveSpaceMessage(activeMessage)
                    } else {
                        stringResource(R.string.manage_space_msg_import_interrupted)
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("manage-space-message"),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isError) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = messageText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isError) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    if (activeMessage != null) {
                                        onAction(ManageSpaceAction.DismissMessage)
                                    } else {
                                        onDismissInterrupted()
                                    }
                                },
                                modifier = Modifier.testTag("manage-space-dismiss-message")
                            ) {
                                Text(stringResource(R.string.manage_space_dismiss))
                            }
                        }
                    }
                }
            }

            if (state.isLoading && state.ghosts.isEmpty()) {
                item(key = "loading") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp)
                            .testTag("manage-space-loading"),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Text(
                            text = stringResource(R.string.manage_space_loading),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            } else if (state.ghosts.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(R.string.manage_space_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(vertical = 16.dp)
                            .testTag("manage-space-empty")
                    )
                }
            } else {
                items(state.ghosts, key = { "ghost:${it.directoryId}" }) { ghost ->
                    GhostSpaceRow(
                        ghost = ghost,
                        isSelected = ghost.directoryId == state.selectedGhostId,
                        canRemove = ghost.isRemovable && canUseRootActions,
                        sizeText = formatGhostSize(context, ghost.bytes, ghost.partialMeasurement),
                        onRemove = { onAction(ManageSpaceAction.RequestRemove(ghost.directoryId)) }
                    )
                }
            }
            item(key = "clear-all") {
                OutlinedButton(
                    onClick = { onAction(ManageSpaceAction.RequestClearAllData) },
                    enabled = canUseRootActions,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("manage-space-clear-all")
                ) {
                    Text(stringResource(R.string.manage_space_clear_all_action))
                }
            }
        }
    }

    state.confirmingRemoval?.let { target ->
        val targetSizeText = formatGhostSize(context, target.bytes, target.partialMeasurement)
        val isSelected = target.directoryId == state.selectedGhostId
        AlertDialog(
            modifier = Modifier.testTag("manage-space-confirm-dialog"),
            onDismissRequest = { onAction(ManageSpaceAction.CancelRemove) },
            title = {
                Text(stringResource(R.string.manage_space_confirm_remove_title, target.displayName))
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(stringResource(R.string.manage_space_confirm_remove_body, targetSizeText))
                    if (isSelected) {
                        Text(stringResource(R.string.manage_space_confirm_remove_selected_note))
                    }
                    if (target.isCorrupted) {
                        Text(stringResource(R.string.manage_space_confirm_remove_unreadable_note))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { onAction(ManageSpaceAction.ConfirmRemove) },
                    enabled = canAct,
                    modifier = Modifier.testTag("manage-space-confirm-remove")
                ) {
                    Text(stringResource(R.string.manage_space_confirm_remove_action))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { onAction(ManageSpaceAction.CancelRemove) },
                    modifier = Modifier.testTag("manage-space-cancel-remove")
                ) {
                    Text(stringResource(R.string.manage_space_cancel))
                }
            }
        )
    }
    if (state.confirmingClearAllData) {
        ClearAllDataDialog(enabled = canAct, onAction = onAction)
    }
}

@Composable
private fun ClearAllDataDialog(enabled: Boolean, onAction: (ManageSpaceAction) -> Unit) {
    val cancel = { onAction(ManageSpaceAction.CancelClearAllData) }
    AlertDialog(
        modifier = Modifier.testTag("manage-space-confirm-clear-all-dialog"),
        onDismissRequest = cancel,
        title = { Text(stringResource(R.string.manage_space_confirm_clear_all_title)) },
        text = {
            Text(
                text = stringResource(R.string.manage_space_confirm_clear_all_body),
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onAction(ManageSpaceAction.ConfirmClearAllData) },
                enabled = enabled,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("manage-space-confirm-clear-all")
            ) {
                Text(stringResource(R.string.manage_space_confirm_clear_all_action))
            }
        },
        dismissButton = {
            TextButton(
                onClick = cancel,
                modifier = Modifier.testTag("manage-space-cancel-clear-all")
            ) {
                Text(stringResource(R.string.manage_space_cancel))
            }
        }
    )
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun GhostSpaceRow(
    ghost: InstalledGhostSpace,
    isSelected: Boolean,
    canRemove: Boolean,
    sizeText: String,
    onRemove: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("manage-space-row-${ghost.directoryId}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = ghost.displayName,
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (ghost.displayName != ghost.directoryId) {
                        Text(
                            text = stringResource(R.string.manage_space_directory_id, ghost.directoryId),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = sizeText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("manage-space-size-${ghost.directoryId}")
                    )
                }
                if (canRemove) {
                    val removeDescription = stringResource(
                        R.string.manage_space_remove_content_description,
                        ghost.displayName
                    )
                    OutlinedButton(
                        onClick = onRemove,
                        modifier = Modifier
                            .semantics { contentDescription = removeDescription }
                            .testTag("manage-space-remove-${ghost.directoryId}")
                    ) {
                        Text(stringResource(R.string.manage_space_remove_action))
                    }
                }
            }

            if (ghost.isBundled || isSelected || ghost.isCorrupted) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (ghost.isBundled) {
                        SpaceBadge(
                            label = stringResource(R.string.manage_space_badge_bundled),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            tag = "manage-space-badge-bundled-${ghost.directoryId}"
                        )
                    }
                    if (isSelected) {
                        SpaceBadge(
                            label = stringResource(R.string.manage_space_badge_selected),
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            tag = "manage-space-badge-selected-${ghost.directoryId}"
                        )
                    }
                    if (ghost.isCorrupted) {
                        SpaceBadge(
                            label = stringResource(R.string.manage_space_badge_unreadable),
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            tag = "manage-space-badge-unreadable-${ghost.directoryId}"
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SpaceBadge(
    label: String,
    containerColor: Color,
    contentColor: Color,
    tag: String
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.testTag(tag)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun BackArrowIcon() {
    val tint = LocalContentColor.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(Modifier.size(24.dp)) {
        val strokeWidth = 2.dp.toPx()
        val tipX = if (isRtl) size.width * 0.78f else size.width * 0.22f
        val tailX = if (isRtl) size.width * 0.22f else size.width * 0.78f
        val midY = size.height * 0.5f
        val chevronOffsetX = if (isRtl) -size.width * 0.24f else size.width * 0.24f
        val chevronOffsetY = size.height * 0.24f
        drawLine(
            color = tint,
            start = Offset(tipX, midY),
            end = Offset(tailX, midY),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )
        val chevron = Path().apply {
            moveTo(tipX + chevronOffsetX, midY - chevronOffsetY)
            lineTo(tipX, midY)
            lineTo(tipX + chevronOffsetX, midY + chevronOffsetY)
        }
        drawPath(
            path = chevron,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
private fun formatGhostSize(context: Context, bytes: Long, partial: Boolean): String {
    val formatted = Formatter.formatShortFileSize(context, bytes)
    return if (partial) stringResource(R.string.manage_space_partial_size, formatted) else formatted
}

@Composable
private fun resolveSpaceMessage(message: SpaceMessage): String = when (message) {
    SpaceMessage.ScanFailed -> stringResource(R.string.manage_space_msg_scan_failed)
    SpaceMessage.ImportFailed -> stringResource(R.string.manage_space_msg_import_failed)
    SpaceMessage.ImportCancelled -> stringResource(R.string.manage_space_msg_import_cancelled)
    SpaceMessage.ImportInterrupted -> stringResource(R.string.manage_space_msg_import_interrupted)
    is SpaceMessage.ImportInstalled ->
        stringResource(R.string.manage_space_msg_import_installed, message.directoryId)
    is SpaceMessage.ImportRefused ->
        if (message.directoryId.isBlank()) {
            stringResource(R.string.manage_space_msg_import_refused)
        } else {
            stringResource(R.string.manage_space_msg_import_refused_id, message.directoryId)
        }
    is SpaceMessage.Removed ->
        stringResource(R.string.manage_space_msg_removed, message.directoryId)
    SpaceMessage.RemovalFailed -> stringResource(R.string.manage_space_msg_remove_failed)
    SpaceMessage.RemovalChanged -> stringResource(R.string.manage_space_msg_remove_stale)
    SpaceMessage.RemovalBlockedQuarantined ->
        stringResource(R.string.manage_space_msg_remove_blocked_quarantined)
    SpaceMessage.ClearAllDataFailed -> stringResource(R.string.manage_space_msg_clear_all_failed)
}
