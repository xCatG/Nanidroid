package com.cattailsw.nanidroid.install

import androidx.lifecycle.SavedStateHandle
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Retains one origin's picker lifecycle across host recreation. */
class ImportPickerController(
    private val origin: ImportOrigin,
    private val coordinator: ImportCoordinator?,
    private val saved: SavedStateHandle,
    private val attempts: ImportAttemptStore?,
    private val scope: CoroutineScope
) {
    private val mutableInterrupted = MutableStateFlow(false)
    val interrupted: StateFlow<Boolean> = mutableInterrupted
    private val mutableForeignBusy = MutableStateFlow(isForeignBusy(coordinator?.state?.value))
    val foreignBusy: StateFlow<Boolean> = mutableForeignBusy
    private val mutableState = MutableStateFlow<ImportState>(originState())
    val state: StateFlow<ImportState> = mutableState

    private fun originState(): ImportState =
        coordinator?.state?.value?.takeIf { it.origin == origin } ?: ImportState.Idle

    private fun isForeignBusy(current: ImportState?): Boolean =
        current != null && current.origin != null && current.origin != origin

    private val restoreLock = Mutex()
    private var restored = false
    private val mutableOwnedAttemptId = MutableStateFlow(
        saved.get<String>("import_attempt_id")?.takeIf { it == originState().attemptId }
    )
    val ownedAttempt: StateFlow<String?> = mutableOwnedAttemptId
    private var ownedAttemptId: String?
        get() = mutableOwnedAttemptId.value
        set(value) {
            mutableOwnedAttemptId.value = value
        }
    private var accepting = false
    private val activityStarted = MutableStateFlow(false)
    private var activeImportHost: Any? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator?.state?.collect { current ->
                val visible = current.takeIf { it.origin == origin } ?: ImportState.Idle
                if (restored) rememberOwnedAttempt(visible)
                mutableForeignBusy.value = isForeignBusy(current)
                mutableState.value = visible
            }
        }
    }

    fun onActivityStart(host: Any) {
        setActivityStarted(host, true)
        scope.launch { restoreAttempt() }
    }

    fun setActivityStarted(host: Any, started: Boolean) {
        if (started) {
            activeImportHost = host
            activityStarted.value = true
        } else if (activeImportHost === host) {
            activeImportHost = null
            activityStarted.value = false
        }
    }

    /** The retained ViewModel owns a returned URI until it is admitted or interrupted. */
    fun submitPickerResult(openSource: (() -> InputStream)?) {
        scope.launch {
            acceptPickerResult(openSource, awaitStarted = { activityStarted.first { it } })
        }
    }

    suspend fun restoreAttempt() = restoreLock.withLock {
        if (restored) return@withLock
        val id = saved.get<String>("import_attempt_id")
        val phase = saved.get<String>("import_phase")
        val live = originState()
        if (id != null && live.attemptId == id) {
            // Rotation retains the application-owned attempt, including completed prompts.
            ownedAttemptId = id
        } else if (id != null && phase == "picking" &&
            try { attempts?.wasConsumed(id) } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { true } == false &&
            coordinator?.restorePicking(id, origin) == true
        ) {
            // This is the first copy after a picker outlived the process.
            ownedAttemptId = id
        } else if (id != null && ownedAttemptId == id && live == ImportState.Idle) {
            // The live attempt matched at construction was already acknowledged before restoreAttempt().
            ownedAttemptId = null
            clearSaved()
        } else if (id != null) {
            clearSaved()
            // A completed result was already presented; only unfinished attempts are reported.
            if (phase != "completed") mutableInterrupted.value = true
        }
        restored = true
        rememberOwnedAttempt(originState())
    }

    fun beginPicking(): String? {
        if (!restored) return null
        val id = coordinator?.beginPicking(origin) ?: return null
        ownedAttemptId = id
        mutableInterrupted.value = false
        saveAttempt(id, "picking")
        return id
    }

    fun launchImport(launchPicker: () -> Unit) {
        val id = beginPicking() ?: return
        try {
            launchPicker()
        } catch (_: Exception) {
            coordinator?.abandonPicking(id, origin)
            mutableInterrupted.value = true
        }
    }

    suspend fun acceptPickerResult(
        openSource: (() -> InputStream)?,
        awaitStarted: suspend () -> Unit = {}
    ) {
        restoreAttempt()
        val coordinator = coordinator ?: return
        val id = ownedAttemptId ?: return
        if (coordinator.state.value != ImportState.Picking(id, origin) || accepting) return
        accepting = true
        try {
            if (openSource != null) {
                try {
                    if (attempts?.consume(id) != true) {
                        coordinator.acceptResult(id, origin, null)
                        mutableInterrupted.value = true
                        return
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    coordinator.acceptResult(id, origin, null)
                    mutableInterrupted.value = true
                    return
                }
                saveAttempt(id, "running")
            }
            awaitStarted()
            coordinator.acceptResult(id, origin, openSource)
        } finally {
            withContext(NonCancellable) { coordinator.abandonPicking(id, origin) }
            accepting = false
        }
    }

    fun cancelImport() {
        val running = originState() as? ImportState.Running ?: return
        coordinator?.cancelBeforePublication(running.attemptId, origin)
    }

    fun acknowledge(id: String) {
        coordinator?.acknowledge(id, origin)
    }

    fun dismissInterrupted() {
        mutableInterrupted.value = false
    }

    fun cancelRunningOnStop() {
        val id = ownedAttemptId ?: return
        coordinator?.cancelBeforePublication(id, origin)
    }

    fun discardOwnedAttempt() {
        val id = ownedAttemptId ?: return
        coordinator?.discardOwnedAttempt(id, origin)
    }

    fun ownsAttempt(attemptId: String): Boolean = ownedAttemptId == attemptId

    private fun rememberOwnedAttempt(state: ImportState) {
        val id = ownedAttemptId ?: return
        if (state.attemptId != id) {
            ownedAttemptId = null
            clearSaved()
            return
        }
        when (state) {
            is ImportState.Picking -> saveAttempt(id, "picking")
            is ImportState.Running -> saveAttempt(id, "running")
            is ImportState.Completed -> saveAttempt(id, "completed")
            ImportState.Idle -> Unit
        }
    }

    private fun clearSaved() {
        saved.remove<String>("import_attempt_id")
        saved.remove<String>("import_phase")
    }

    private fun saveAttempt(id: String, phase: String) {
        saved["import_attempt_id"] = id
        saved["import_phase"] = phase
    }
}
