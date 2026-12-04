package com.cattailsw.nanidroid.space

import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.install.ImportOrigin
import com.cattailsw.nanidroid.install.ImportOutcome
import com.cattailsw.nanidroid.install.ImportState
import com.cattailsw.nanidroid.introspection.IntrospectionNode
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class ManageSpaceStore(
    private val coordinator: GhostSpaceCoordinator,
    private val importCoordinator: ImportCoordinator,
    private val applicationScope: CoroutineScope,
    private val importPicker: ImportPickerPort,
    observationScope: CoroutineScope = applicationScope
) {
    private val lock = Any()
    private val logger = Logger.getLogger(ManageSpaceStore::class.java.name)
    private val mutableState = MutableStateFlow(
        ManageSpaceState(
            selectedGhostId = coordinator.selectedGhostId.value,
            operation = importCoordinator.state.value.operation()
        )
    )
    val state: StateFlow<ManageSpaceState> = mutableState
    private var version = 0L
    private var scanGeneration = 0L

    init {
        observationScope.launch {
            coordinator.selectedGhostId.collect { id -> update { copy(selectedGhostId = id) } }
        }
        observationScope.launch {
            importCoordinator.state.collect(::onImportChanged)
        }
        refresh()
    }

    fun introspection(): IntrospectionNode = synchronized(lock) {
        manageSpaceIntrospectionNode(state.value, version, ::dispatchSnapshot)
    }

    fun dispatch(action: ManageSpaceAction): Boolean = synchronized(lock) { apply(action) }

    private fun dispatchSnapshot(expectedVersion: Long, action: ManageSpaceAction): Boolean = synchronized(lock) {
        expectedVersion == version && apply(action)
    }

    private fun apply(action: ManageSpaceAction): Boolean {
        val current = state.value
        val confirmation = current.confirmingRemoval
        val canMutate = current.canMutate && importCoordinator.state.value.operation() == SpaceOperation.Idle
        if (confirmation != null) {
            when (action) {
                ManageSpaceAction.CancelRemove -> update { copy(confirmingRemoval = null) }
                ManageSpaceAction.ConfirmRemove -> {
                    if (!canMutate) return false
                    remove(confirmation)
                }
                else -> return false
            }
            return true
        }
        when (action) {
            ManageSpaceAction.Refresh -> {
                if (!canMutate) return false
                refresh()
            }
            ManageSpaceAction.StartImport -> {
                if (!canMutate) return false
                try {
                    importPicker.launchPicker()
                } catch (error: Exception) {
                    logger.log(Level.WARNING, "Unable to launch ghost picker", error)
                    update { copy(message = SpaceMessage.ImportInterrupted) }
                }
            }
            ManageSpaceAction.CancelImport -> {
                val attempt = importCoordinator.state.value as? ImportState.Running ?: return false
                if (attempt.origin != ImportOrigin.MANAGE_SPACE) return false
                importCoordinator.cancelBeforePublication(attempt.attemptId, attempt.origin)
            }
            ManageSpaceAction.DismissMessage -> {
                if (current.message == null) return false
                update { copy(message = null) }
            }
            is ManageSpaceAction.RequestRemove -> {
                if (!canMutate) return false
                val ghost = current.ghosts.find { it.directoryId == action.directoryId && it.isRemovable }
                    ?: return false
                update { copy(confirmingRemoval = ghost) }
            }
            ManageSpaceAction.ConfirmRemove, ManageSpaceAction.CancelRemove -> return false
        }
        return true
    }

    private fun remove(ghost: InstalledGhostSpace) {
        update {
            copy(confirmingRemoval = null, operation = SpaceOperation.Removing(ghost.directoryId), message = null)
        }
        applicationScope.launch {
            val outcome = coordinator.removeGhost(ghost.directoryId, ghost.incarnation)
            synchronized(lock) {
                update {
                    copy(
                        operation = importCoordinator.state.value.operation(),
                        message = when (outcome) {
                            RemovalOutcome.Removed -> SpaceMessage.Removed(ghost.directoryId)
                            RemovalOutcome.Changed -> SpaceMessage.RemovalChanged
                            RemovalOutcome.BlockedQuarantined -> SpaceMessage.RemovalBlockedQuarantined
                            RemovalOutcome.Failed -> SpaceMessage.RemovalFailed
                        }
                    )
                }
                refresh()
            }
        }
    }

    private fun onImportChanged(import: ImportState) = synchronized(lock) {
        update {
            copy(operation = operation.takeIf { it is SpaceOperation.Removing } ?: import.operation())
        }
        if (import is ImportState.Completed) {
            val outcome = import.outcome
            if (import.origin == ImportOrigin.MANAGE_SPACE) {
                update {
                    copy(
                        message = when (outcome) {
                            is ImportOutcome.Installed -> SpaceMessage.ImportInstalled(outcome.directoryId)
                            is ImportOutcome.Refused -> SpaceMessage.ImportRefused(outcome.directoryId)
                            is ImportOutcome.Failed -> SpaceMessage.ImportFailed
                            ImportOutcome.Cancelled -> SpaceMessage.ImportCancelled
                        }
                    )
                }
                importCoordinator.acknowledge(import.attemptId, import.origin)
            }
            if (outcome is ImportOutcome.Installed) refresh()
        }
    }

    private fun refresh() {
        val generation = synchronized(lock) {
            update { copy(isLoading = true) }
            ++scanGeneration
        }
        applicationScope.launch {
            try {
                val snapshot = coordinator.scan()
                synchronized(lock) {
                    if (generation == scanGeneration) update { copy(isLoading = false, ghosts = snapshot.ghosts) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.log(Level.WARNING, "Unable to scan ghost storage", error)
                synchronized(lock) {
                    if (generation == scanGeneration) {
                        update { copy(isLoading = false, message = SpaceMessage.ScanFailed) }
                    }
                }
            }
        }
    }

    private fun update(reducer: ManageSpaceState.() -> ManageSpaceState) = synchronized(lock) {
        val current = state.value
        val next = current.reducer()
        if (current != next) {
            ++version
            mutableState.value = next
        }
    }
}

internal val ManageSpaceState.canMutate: Boolean
    get() = !isLoading && operation == SpaceOperation.Idle

private fun ImportState.operation(): SpaceOperation = when {
    this == ImportState.Idle -> SpaceOperation.Idle
    origin != ImportOrigin.MANAGE_SPACE -> if (this is ImportState.Picking || this is ImportState.Running) {
        SpaceOperation.ForeignImport
    } else {
        SpaceOperation.Idle
    }
    this is ImportState.Running -> SpaceOperation.Importing
    this is ImportState.Picking -> SpaceOperation.Picking
    else -> SpaceOperation.Idle
}
