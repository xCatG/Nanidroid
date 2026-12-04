package com.cattailsw.nanidroid.space

const val BUNDLED_GHOST_ID = "nanidroid"

data class InstalledGhostSpace(
    val directoryId: String,
    val displayName: String,
    val bytes: Long,
    val isBundled: Boolean,
    val isCorrupted: Boolean,
    val partialMeasurement: Boolean,
    val incarnation: Long
) {
    val isRemovable: Boolean get() = !isBundled
}

data class GhostStorageSnapshot(val ghosts: List<InstalledGhostSpace>)

enum class RemovalOutcome { Removed, Changed, BlockedQuarantined, Failed }

data class ManageSpaceState(
    val ghosts: List<InstalledGhostSpace> = emptyList(),
    val selectedGhostId: String = BUNDLED_GHOST_ID,
    val isLoading: Boolean = true,
    val operation: SpaceOperation = SpaceOperation.Idle,
    val confirmingRemoval: InstalledGhostSpace? = null,
    val message: SpaceMessage? = null
)

sealed interface SpaceOperation {
    data object Idle : SpaceOperation
    data object Picking : SpaceOperation
    data object Importing : SpaceOperation
    data object ForeignImport : SpaceOperation
    data class Removing(val directoryId: String) : SpaceOperation
}

sealed interface SpaceMessage {
    data object ScanFailed : SpaceMessage
    data object ImportFailed : SpaceMessage
    data object ImportCancelled : SpaceMessage
    data object ImportInterrupted : SpaceMessage
    data class ImportInstalled(val directoryId: String) : SpaceMessage
    data class ImportRefused(val directoryId: String) : SpaceMessage
    data class Removed(val directoryId: String) : SpaceMessage
    data object RemovalFailed : SpaceMessage
    data object RemovalChanged : SpaceMessage
    data object RemovalBlockedQuarantined : SpaceMessage
}

sealed interface ManageSpaceAction {
    data object Refresh : ManageSpaceAction
    data object StartImport : ManageSpaceAction
    data object CancelImport : ManageSpaceAction
    data object DismissMessage : ManageSpaceAction
    data class RequestRemove(val directoryId: String) : ManageSpaceAction
    data object ConfirmRemove : ManageSpaceAction
    data object CancelRemove : ManageSpaceAction
}

fun interface ImportPickerPort {
    fun launchPicker()
}
