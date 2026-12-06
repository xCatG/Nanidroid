package com.cattailsw.nanidroid.space

import com.cattailsw.nanidroid.introspection.IntrospectionActionSpec
import com.cattailsw.nanidroid.introspection.IntrospectionNode
import com.cattailsw.nanidroid.introspection.IntrospectionValue
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Arr
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Bool
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Null
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Num
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Obj
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Str

internal fun manageSpaceIntrospectionNode(
    state: ManageSpaceState,
    version: Long,
    dispatch: (Long, ManageSpaceAction) -> Boolean
): IntrospectionNode {
    val child = state.confirmingRemoval?.let { ghost ->
        IntrospectionNode(
            name = "confirm_remove_ghost",
            state = Obj(
                linkedMapOf(
                    "ghost" to ghost.introspection(),
                    "selected" to Bool(ghost.directoryId == state.selectedGhostId)
                )
            ),
            actions = buildList {
                if (state.canMutate) add(IntrospectionActionSpec("confirm_remove"))
                add(IntrospectionActionSpec("cancel_remove"))
            },
            child = null,
            snapshotVersion = version
        ) { name, parameters ->
            parameters.isEmpty() && when (name) {
                "confirm_remove" -> state.canMutate && dispatch(version, ManageSpaceAction.ConfirmRemove)
                "cancel_remove" -> dispatch(version, ManageSpaceAction.CancelRemove)
                else -> false
            }
        }
    } ?: if (state.confirmingClearAllData) clearAllDataConfirmationNode(state, version, dispatch) else null
    val actions = if (child != null) emptyList() else buildList {
        if (state.canMutate) {
            add(IntrospectionActionSpec("refresh"))
            if (state.importPickerAvailable) add(IntrospectionActionSpec("start_import"))
            add(IntrospectionActionSpec("clear_all_data"))
            if (state.ghosts.any { it.isRemovable }) {
                add(IntrospectionActionSpec("request_remove", mapOf("directoryId" to "string")))
            }
        }
        if (state.operation == SpaceOperation.Importing) add(IntrospectionActionSpec("cancel_import"))
        if (state.message != null) add(IntrospectionActionSpec("dismiss_message"))
    }
    return IntrospectionNode(
        name = "manage_space",
        state = Obj(
            linkedMapOf(
                "ghosts" to Arr(state.ghosts.map { it.introspection() }),
                "selectedGhostId" to Str(state.selectedGhostId),
                "isLoading" to Bool(state.isLoading),
                "operation" to state.operation.introspection(),
                "message" to (state.message?.introspection() ?: Null)
            )
        ),
        actions = actions,
        child = child,
        snapshotVersion = version
    ) { name, parameters ->
        val spec = actions.find { it.name == name }
        val action = if (spec?.parameters?.keys == parameters.keys) rootAction(name, parameters) else null
        action != null && dispatch(version, action)
    }
}

private fun clearAllDataConfirmationNode(
    state: ManageSpaceState,
    version: Long,
    dispatch: (Long, ManageSpaceAction) -> Boolean
): IntrospectionNode = IntrospectionNode(
    name = "confirm_clear_all_data",
    state = Obj(mapOf("confirmingClearAllData" to Bool(state.confirmingClearAllData))),
    actions = buildList {
        if (state.canMutate) add(IntrospectionActionSpec("confirm_clear_all_data"))
        add(IntrospectionActionSpec("cancel_clear_all_data"))
    },
    child = null,
    snapshotVersion = version
) { name, parameters ->
    parameters.isEmpty() && when (name) {
        "confirm_clear_all_data" -> state.canMutate && dispatch(version, ManageSpaceAction.ConfirmClearAllData)
        "cancel_clear_all_data" -> dispatch(version, ManageSpaceAction.CancelClearAllData)
        else -> false
    }
}

private fun rootAction(name: String, parameters: Map<String, IntrospectionValue>): ManageSpaceAction? =
    when (name) {
        "refresh" -> ManageSpaceAction.Refresh
        "start_import" -> ManageSpaceAction.StartImport
        "clear_all_data" -> ManageSpaceAction.RequestClearAllData
        "cancel_import" -> ManageSpaceAction.CancelImport
        "dismiss_message" -> ManageSpaceAction.DismissMessage
        "request_remove" -> (parameters["directoryId"] as? Str)?.value?.let(ManageSpaceAction::RequestRemove)
        else -> null
    }

private fun InstalledGhostSpace.introspection() = Obj(
    linkedMapOf(
        "directoryId" to Str(directoryId),
        "displayName" to Str(displayName),
        "bytes" to Num(bytes),
        "isBundled" to Bool(isBundled),
        "isCorrupted" to Bool(isCorrupted),
        "partialMeasurement" to Bool(partialMeasurement),
        "isRemovable" to Bool(isRemovable),
        "incarnation" to Num(incarnation)
    )
)

private fun SpaceOperation.introspection(): Obj {
    val kind = when (this) {
        SpaceOperation.Idle -> "idle"
        SpaceOperation.Picking -> "picking"
        SpaceOperation.Importing -> "importing"
        SpaceOperation.ForeignImport -> "foreign_import"
        is SpaceOperation.Removing -> "removing"
    }
    val fields = linkedMapOf<String, IntrospectionValue>("kind" to Str(kind))
    if (this is SpaceOperation.Removing) fields["directoryId"] = Str(directoryId)
    return Obj(fields)
}

private fun SpaceMessage.introspection(): Obj {
    val code = when (this) {
        SpaceMessage.ScanFailed -> "scan_failed"
        SpaceMessage.ImportFailed -> "import_failed"
        SpaceMessage.ImportCancelled -> "import_cancelled"
        SpaceMessage.ImportInterrupted -> "import_interrupted"
        is SpaceMessage.ImportInstalled -> "import_installed"
        is SpaceMessage.ImportRefused -> "import_refused"
        is SpaceMessage.Removed -> "removed"
        SpaceMessage.RemovalFailed -> "removal_failed"
        SpaceMessage.RemovalChanged -> "removal_changed"
        SpaceMessage.RemovalBlockedQuarantined -> "removal_blocked_quarantined"
        SpaceMessage.ClearAllDataFailed -> "clear_all_data_failed"
    }
    val directoryId = when (this) {
        is SpaceMessage.ImportInstalled -> directoryId
        is SpaceMessage.ImportRefused -> directoryId
        is SpaceMessage.Removed -> directoryId
        else -> null
    }
    val fields = linkedMapOf<String, IntrospectionValue>("code" to Str(code))
    if (directoryId != null) fields["directoryId"] = Str(directoryId)
    return Obj(fields)
}
