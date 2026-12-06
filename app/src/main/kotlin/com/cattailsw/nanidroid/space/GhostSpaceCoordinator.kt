package com.cattailsw.nanidroid.space

import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.runtime.GhostRuntime
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class GhostSpaceCoordinator(
    private val storage: GhostStorageManager,
    private val runtime: GhostRuntime,
    private val imports: ImportCoordinator
) {
    private val removals = Mutex()
    private val mutableRemovingDirectoryId = MutableStateFlow<String?>(null)
    val removingDirectoryId: StateFlow<String?> = mutableRemovingDirectoryId.asStateFlow()
    private val logger = Logger.getLogger(GhostSpaceCoordinator::class.java.name)
    val selectedGhostId: StateFlow<String> = runtime.selectedGhostId

    suspend fun scan(): GhostStorageSnapshot = storage.scan().also {
        refresh("Unable to refresh selected ghost") { runtime.refreshSelectedGhost() }
    }

    suspend fun removeGhost(directoryId: String, expectedIncarnation: Long): RemovalOutcome = removals.withLock {
        mutableRemovingDirectoryId.value = directoryId
        try {
            if (!storage.matches(directoryId, expectedIncarnation)) return@withLock RemovalOutcome.Changed
            val outcome = try {
                if (!runtime.reserveAndDeactivate(directoryId)) return@withLock RemovalOutcome.BlockedQuarantined
                val caller = currentCoroutineContext().minusKey(kotlinx.coroutines.Job)
                storage.remove(directoryId, expectedIncarnation) {
                    withContext(caller) { imports.invalidateDeferredPrompt(directoryId) }
                }
            } finally {
                withContext(NonCancellable) { runtime.releaseRemoval(directoryId) }
            }
            if (outcome == RemovalOutcome.Removed) {
                refresh("Unable to refresh the ghost list") { runtime.refreshInstalledChoices() }
                refresh("Unable to refresh selected ghost") { runtime.refreshSelectedGhost() }
            }
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.log(Level.WARNING, "Unable to remove installed ghost", error)
            RemovalOutcome.Failed
        } finally {
            mutableRemovingDirectoryId.value = null
        }
    }

    private suspend fun refresh(message: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.log(Level.WARNING, message, error)
        }
    }
}
