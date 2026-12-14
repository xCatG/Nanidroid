package com.cattailsw.nanidroid.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cattailsw.nanidroid.install.ImportAttemptStore
import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.install.ImportOrigin
import com.cattailsw.nanidroid.install.ImportPickerController
import com.cattailsw.nanidroid.llm.GhostLlmBackend
import com.cattailsw.nanidroid.llm.NanoGhostLlmBackend
import com.cattailsw.nanidroid.runtime.DialogueToken
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.InteractionToken
import com.cattailsw.nanidroid.runtime.RenderedMoveSource
import com.cattailsw.nanidroid.runtime.StageState
import java.io.InputStream
import kotlinx.coroutines.flow.StateFlow

class StageViewModel(
    private val runtime: GhostRuntime,
    private val coordinator: ImportCoordinator? = null,
    private val saved: SavedStateHandle = SavedStateHandle(),
    private val attempts: ImportAttemptStore? = null,
    private val ghostLlmBackend: GhostLlmBackend = NanoGhostLlmBackend()
) : ViewModel() {
    val state: StateFlow<StageState> = runtime.state
    val chat by lazy { GhostChatController(runtime, ghostLlmBackend, viewModelScope) }

    fun onHostStop() = chat.onHostStop()

    override fun onCleared() {
        ghostLlmBackend.close()
    }

    private val picker = ImportPickerController(ImportOrigin.STAGE, coordinator, saved, attempts, viewModelScope)
    val importState = picker.state
    val importInterrupted = picker.interrupted
    val importForeignBusy: StateFlow<Boolean> = picker.foreignBusy

    fun onImportActivityStart(host: Any) = picker.onActivityStart(host)
    fun setImportActivityStarted(host: Any, started: Boolean) = picker.setActivityStarted(host, started)
    fun submitPickerResult(openSource: (() -> InputStream)?) = picker.submitPickerResult(openSource)
    suspend fun restoreAttempt() = picker.restoreAttempt()
    fun beginImport() = picker.beginPicking()
    fun launchImport(launchPicker: () -> Unit) = picker.launchImport(launchPicker)
    suspend fun acceptPickerResult(openSource: (() -> InputStream)?, awaitStarted: suspend () -> Unit = {}) =
        picker.acceptPickerResult(openSource, awaitStarted)

    fun cancelImport() = picker.cancelImport()
    fun acknowledgeImport(id: String) = picker.acknowledge(id)
    fun dismissInterrupted() = picker.dismissInterrupted()

    suspend fun start(language: String) = runtime.start(language)
    fun setResumed(resumed: Boolean) = runtime.setResumed(resumed)
    fun click(speaker: Int, x: Int, y: Int, collisionSurfaceId: Int, origin: DialogueToken?) =
        runtime.click(speaker, x, y, collisionSurfaceId, origin)
    fun doubleClick(
        speaker: Int, x: Int, y: Int, collisionSurfaceId: Int,
        origin: DialogueToken?
    ) = runtime.doubleClick(speaker, x, y, collisionSurfaceId, origin)
    fun move(speaker: Int, x: Int, y: Int, collisionSurfaceId: Int, source: RenderedMoveSource) =
        runtime.move(speaker, x, y, collisionSurfaceId, source)
    fun cancelMove(speaker: Int) = runtime.cancelMove(speaker)
    fun choose(token: InteractionToken) = runtime.choose(token)
    fun claimHostUiRequest(requestId: Long) = runtime.claimHostUiRequest(requestId)
    fun submitInput(token: InteractionToken, text: String) = runtime.submitInput(token, text)
    fun cancelInput(token: InteractionToken) = runtime.cancelInput(token)
    fun isCurrentDialogue(token: DialogueToken) = runtime.isCurrentDialogue(token)
    fun isFarewellInput(token: InteractionToken) = runtime.isFarewellInput(token)
    fun selectGhost(directoryId: String) = runtime.selectGhost(directoryId)
    fun confirmSwitch() {
        runtime.confirmSwitch()
    }
    fun dismissSwitch() = runtime.dismissSwitch()
    fun close() {
        cancelImport()
        runtime.close()
    }
}
