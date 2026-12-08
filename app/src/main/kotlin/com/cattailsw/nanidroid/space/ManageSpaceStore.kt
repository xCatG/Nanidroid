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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class ManageSpaceStore(
    private val coordinator: GhostSpaceCoordinator,
    private val importCoordinator: ImportCoordinator,
    private val applicationScope: CoroutineScope,
    private val importPicker: ImportPickerPort,
    private val clearAllDataPort: ClearAllDataPort,
    private val observationScope: CoroutineScope = applicationScope,
    private val ownsAttempt: (String) -> Boolean = { true },
    ownedAttempt: StateFlow<String?>? = null
) {
    private val lock = Any()
    private val logger = Logger.getLogger(ManageSpaceStore::class.java.name)
    private val mutableState = MutableStateFlow(
        ManageSpaceState(selectedGhostId = coordinator.selectedGhostId.value).withCurrentOperations()
    )
    val state: StateFlow<ManageSpaceState> = mutableState
    private var version = 0L
    private var scanGeneration = 0L
    private var scanJob: Job? = null
    private var seenInstallVersion = importCoordinator.installationVersion.value

    init {
        observationScope.launch {
            coordinator.selectedGhostId.collect { id -> update { copy(selectedGhostId = id) } }
        }
        observationScope.launch {
            importCoordinator.state.collect(::onImportChanged)
        }
        ownedAttempt?.let { flow ->
            observationScope.launch {
                flow.collect { onImportChanged(importCoordinator.state.value) }
            }
        }
        observationScope.launch {
            importCoordinator.installationVersion.collect { version ->
                val shouldRefresh = synchronized(lock) {
                    if (version > seenInstallVersion) {
                        seenInstallVersion = version
                        true
                    } else {
                        false
                    }
                }
                if (shouldRefresh) refresh()
            }
        }
        observationScope.launch {
            coordinator.removingDirectoryId.collect { synchronized(lock) { syncOperations() } }
        }
        refresh()
    }

    fun introspection(): IntrospectionNode = synchronized(lock) {
        manageSpaceIntrospectionNode(state.value.withCurrentOperations(), version, ::dispatchSnapshot)
    }

    fun dispatch(action: ManageSpaceAction): Boolean = synchronized(lock) { apply(action) }

    private fun dispatchSnapshot(expectedVersion: Long, action: ManageSpaceAction): Boolean = synchronized(lock) {
        expectedVersion == version && apply(action)
    }

    private fun apply(action: ManageSpaceAction): Boolean {
        val current = state.value
        val confirmation = current.confirmingRemoval
        val import = importCoordinator.state.value
        val canMutate = current.canMutate && coordinator.removingDirectoryId.value == null &&
            import.operation() == SpaceOperation.Idle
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
        if (current.confirmingClearAllData) {
            when (action) {
                ManageSpaceAction.CancelClearAllData -> update { copy(confirmingClearAllData = false) }
                ManageSpaceAction.ConfirmClearAllData -> {
                    if (!canMutate) return false
                    clearAllAppData()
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
                if (!canMutate || import != ImportState.Idle) return false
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
            ManageSpaceAction.RequestClearAllData -> {
                if (!canMutate) return false
                update { copy(confirmingClearAllData = true) }
            }
            ManageSpaceAction.ConfirmRemove, ManageSpaceAction.CancelRemove, ManageSpaceAction.ConfirmClearAllData,
            ManageSpaceAction.CancelClearAllData -> return false
        }
        return true
    }

    private fun clearAllAppData() {
        update { copy(confirmingClearAllData = false, message = null) }
        try {
            if (clearAllDataPort.clearAllAppData()) return
        } catch (error: Exception) {
            logger.log(Level.WARNING, "Unable to clear all app data", error)
        }
        update { copy(message = SpaceMessage.ClearAllDataFailed) }
    }

    private fun remove(ghost: InstalledGhostSpace) {
        update {
            copy(confirmingRemoval = null, operation = SpaceOperation.Removing(ghost.directoryId), message = null)
        }
        applicationScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome = coordinator.removeGhost(ghost.directoryId, ghost.incarnation)
            synchronized(lock) {
                update {
                    copy(
                        message = when (outcome) {
                            RemovalOutcome.Removed -> SpaceMessage.Removed(ghost.directoryId)
                            RemovalOutcome.Changed -> SpaceMessage.RemovalChanged
                            RemovalOutcome.BlockedQuarantined -> SpaceMessage.RemovalBlockedQuarantined
                            RemovalOutcome.Failed -> SpaceMessage.RemovalFailed
                        }
                    )
                }
                syncOperations()
            }
        }
    }

    private fun onImportChanged(import: ImportState) = synchronized(lock) {
        syncOperations()
        if (import is ImportState.Completed && import.origin == ImportOrigin.MANAGE_SPACE &&
            ownsAttempt(import.attemptId)
        ) {
            val outcome = import.outcome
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
    }

    private fun syncOperations() {
        val wasRemoving = state.value.operation is SpaceOperation.Removing
        update { withCurrentOperations() }
        if (wasRemoving && state.value.operation !is SpaceOperation.Removing) refresh()
    }

    private fun ManageSpaceState.withCurrentOperations(): ManageSpaceState {
        val import = importCoordinator.state.value
        val removal = coordinator.removingDirectoryId.value
        return copy(
            operation = if (removal == null) import.operation() else SpaceOperation.Removing(removal),
            importPickerAvailable = import == ImportState.Idle
        )
    }

    private fun refresh() {
        val generation: Long
        val previous: Job?
        synchronized(lock) {
            previous = scanJob
            scanJob = null
            update { copy(isLoading = true) }
            generation = ++scanGeneration
        }
        previous?.cancel()
        val job = observationScope.launch {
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
        var stale = false
        synchronized(lock) {
            if (generation == scanGeneration) {
                if (job.isActive) scanJob = job
            } else {
                stale = true
            }
        }
        if (stale) job.cancel()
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
