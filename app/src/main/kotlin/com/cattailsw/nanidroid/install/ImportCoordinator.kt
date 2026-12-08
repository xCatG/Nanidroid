package com.cattailsw.nanidroid.install

import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.ImportPromptResult
import com.cattailsw.nanidroid.runtime.InstallEventSink
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.util.bestEffort
import java.io.InputStream
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Application-owned picker attempt; filesystem transactions remain in [GhostImporter]. */
class ImportCoordinator(
    private val importer: GhostImporter,
    private val runtime: GhostRuntime,
    private val scope: CoroutineScope
) {
    private val mutableState = MutableStateFlow<ImportState>(ImportState.Idle)
    val state: StateFlow<ImportState> = mutableState
    private val mutableInstallationVersion = MutableStateFlow(0L)
    val installationVersion: StateFlow<Long> = mutableInstallationVersion
    private var running: Job? = null
    private var pickingSink: InstallEventSink? = null
    private var discardAttemptId: String? = null
    private val logger = Logger.getLogger(javaClass.name)

    /** A stage offer whose result the user closed before the prompt was shown. */
    @Volatile private var acknowledgedPrompt: ImportState.Completed? = null

    init {
        scope.launch {
            runtime.state.collect { stage ->
                val ready = stage as? StageState.Ready
                val completed = mutableState.value as? ImportState.Completed
                if (stage == StageState.Finished) {
                    // A finished session's result is not reopened by a later launch in this process.
                    acknowledgedPrompt = null
                    if (completed?.origin == ImportOrigin.STAGE) mutableState.compareAndSet(completed, ImportState.Idle)
                    return@collect
                }
                acknowledgedPrompt?.let { prompt ->
                    if (ready != null && mutableState.value == ImportState.Idle &&
                        prompt.promptResult == ImportPromptResult.Deferred
                    ) {
                        offerPrompt(prompt)
                    }
                }
                if (completed != null && completed.pendingPrompt) {
                    if (completed.promptResult == ImportPromptResult.Shown &&
                        ready?.switchPrompt?.directoryId != completed.pendingDirectoryId
                    ) {
                        // Dismissing or confirming the prompt completes the attempt.
                        mutableState.compareAndSet(completed, ImportState.Idle)
                    } else if (ready != null && completed.promptResult == ImportPromptResult.Deferred) {
                        offerPrompt(completed)
                    }
                }
            }
        }
    }

    fun beginPicking(origin: ImportOrigin = ImportOrigin.STAGE): String? {
        val current = state.value
        if (current is ImportState.Picking || current is ImportState.Running ||
            (current is ImportState.Completed && current.origin != origin)
        ) return null
        if (origin == ImportOrigin.STAGE) acknowledgedPrompt = null
        val id = UUID.randomUUID().toString()
        pickingSink = if (origin == ImportOrigin.STAGE) runtime.beginImportEvents() else null
        mutableState.value = ImportState.Picking(id, origin)
        return id
    }

    /** Admit only a never-started picker restored after process recreation. */
    fun restorePicking(attemptId: String, origin: ImportOrigin = ImportOrigin.STAGE): Boolean {
        if (attemptId.isBlank() || mutableState.value != ImportState.Idle) return false
        if (origin == ImportOrigin.STAGE) acknowledgedPrompt = null
        pickingSink = null
        mutableState.value = ImportState.Picking(attemptId, origin)
        return true
    }

    fun abandonPicking(attemptId: String, origin: ImportOrigin = ImportOrigin.STAGE) {
        if (mutableState.value != ImportState.Picking(attemptId, origin)) return
        pickingSink = null
        mutableState.value = ImportState.Idle
    }

    fun acceptResult(
        attemptId: String,
        origin: ImportOrigin,
        openSource: (() -> InputStream)?
    ) {
        if (mutableState.value != ImportState.Picking(attemptId, origin)) return
        val sink = pickingSink
        pickingSink = null
        if (openSource == null) {
            mutableState.value = ImportState.Idle
            return
        }
        mutableState.value = ImportState.Running(attemptId, origin)
        if (origin == ImportOrigin.STAGE) runtime.setImportRunning(true)
        running = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var beginSent = false
            val outcome = try {
                importer.importArchive(openSource) { metadata ->
                    if (sink != null) {
                        sink.emit("OnInstallBegin", references(metadata.directoryId))
                        beginSent = true
                    }
                }
            } catch (_: CancellationException) {
                ImportOutcome.Cancelled
            }
            withContext(NonCancellable) {
                var discarded = false
                try {
                    if (origin == ImportOrigin.STAGE) runtime.setImportRunning(false)
                    if (outcome is ImportOutcome.Installed) {
                        mutableInstallationVersion.update { it + 1 }
                    }
                    discarded = discardAttemptId == attemptId
                    if (mutableState.value != ImportState.Running(attemptId, origin)) return@withContext
                    when (outcome) {
                        is ImportOutcome.Installed -> sink?.emit("OnInstallComplete", references(outcome.directoryId))
                        is ImportOutcome.Refused -> sink?.emit("OnInstallRefuse")
                        is ImportOutcome.Failed -> sink?.emit("OnInstallFailure")
                        ImportOutcome.Cancelled -> if (beginSent) sink?.emit("OnInstallFailure")
                    }
                    val stage = runtime.state.value
                    val shouldRefreshStage = outcome is ImportOutcome.Installed &&
                        (origin == ImportOrigin.STAGE || stage == StageState.Loading || stage is StageState.Ready)
                    if (discarded) {
                        if (shouldRefreshStage) {
                            bestEffort(logger, "Unable to refresh installed ghosts") {
                                runtime.refreshInstalledChoices()
                            }
                        }
                        return@withContext
                    }
                    val completed = ImportState.Completed(
                        attemptId, outcome,
                        pendingDirectoryId = (outcome as? ImportOutcome.Installed)?.directoryId,
                        pendingPrompt = origin == ImportOrigin.STAGE && outcome is ImportOutcome.Installed,
                        origin = origin
                    )
                    mutableState.value = completed
                    // Checked after publishing Completed so a concurrent Finished cannot leave it behind.
                    if (origin == ImportOrigin.STAGE && runtime.state.value == StageState.Finished) {
                        mutableState.compareAndSet(completed, ImportState.Idle)
                        return@withContext
                    }
                    if (shouldRefreshStage) {
                        bestEffort(logger, "Unable to refresh installed ghosts") {
                            runtime.refreshInstalledChoices()
                        }
                        if (completed.pendingPrompt) offerPrompt(completed)
                    }
                } finally {
                    if (discarded || discardAttemptId == attemptId) {
                        mutableState.compareAndSet(ImportState.Running(attemptId, origin), ImportState.Idle)
                    }
                    if (discardAttemptId == attemptId) discardAttemptId = null
                }
            }
        }
    }

    fun acceptResult(attemptId: String, openSource: (() -> InputStream)?) =
        acceptResult(attemptId, ImportOrigin.STAGE, openSource)

    fun cancelBeforePublication(attemptId: String, origin: ImportOrigin) {
        if (mutableState.value == ImportState.Running(attemptId, origin)) running?.cancel()
    }

    fun discardOwnedAttempt(attemptId: String, origin: ImportOrigin) {
        when (val current = mutableState.value) {
            is ImportState.Picking -> if (current.attemptId == attemptId && current.origin == origin) {
                pickingSink = null
                mutableState.value = ImportState.Idle
            }
            is ImportState.Completed -> if (current.attemptId == attemptId && current.origin == origin) {
                acknowledge(attemptId, origin)
            }
            is ImportState.Running -> if (current.attemptId == attemptId && current.origin == origin) {
                discardAttemptId = attemptId
                running?.cancel()
            }
            ImportState.Idle -> Unit
        }
    }

    internal fun cancelBeforePublication() {
        val current = state.value as? ImportState.Running ?: return
        cancelBeforePublication(current.attemptId, ImportOrigin.STAGE)
    }

    fun invalidateDeferredPrompt(directoryId: String) {
        if (acknowledgedPrompt?.pendingDirectoryId == directoryId) acknowledgedPrompt = null
        val current = state.value as? ImportState.Completed ?: return
        if (current.pendingPrompt && current.pendingDirectoryId == directoryId) {
            mutableState.compareAndSet(current, current.copy(pendingPrompt = false, promptResult = null))
        }
    }

    fun acknowledge(attemptId: String, origin: ImportOrigin = ImportOrigin.STAGE) {
        val completed = mutableState.value as? ImportState.Completed ?: return
        if (completed.attemptId != attemptId || completed.origin != origin) return
        if (completed.pendingPrompt && completed.promptResult != ImportPromptResult.Shown) {
            acknowledgedPrompt = completed
        }
        mutableState.value = ImportState.Idle
    }

    private suspend fun offerPrompt(completed: ImportState.Completed) {
        val id = completed.pendingDirectoryId ?: return
        if (!ownsPrompt(completed)) return
        if (runtime.state.value == StageState.Finished) {
            mutableState.compareAndSet(completed, ImportState.Idle)
            if (acknowledgedPrompt == completed) acknowledgedPrompt = null
            return
        }
        val disposition = runtime.offerImportedGhost(id) { ownsPrompt(completed) }
        val deferred = disposition == ImportPromptResult.Deferred
        val updated = completed.copy(
            pendingPrompt = deferred || disposition == ImportPromptResult.Shown,
            promptResult = disposition
        )
        if (acknowledgedPrompt == completed) {
            acknowledgedPrompt = updated.takeIf { deferred }
        } else {
            mutableState.compareAndSet(completed, updated)
        }
    }

    private fun ownsPrompt(completed: ImportState.Completed) =
        mutableState.value == completed || acknowledgedPrompt == completed

    private fun references(id: String) = listOf("ghost", id, id)
}
