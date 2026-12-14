package com.cattailsw.nanidroid.ui

import com.cattailsw.nanidroid.ai.GhostPersonaExtractor
import com.cattailsw.nanidroid.ai.GhostPersonaProfile
import com.cattailsw.nanidroid.ai.GhostReplyTurn
import com.cattailsw.nanidroid.llm.GhostLlmBackend
import com.cattailsw.nanidroid.llm.NanoDownloadState
import com.cattailsw.nanidroid.runtime.CommunicateOutcome
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.runtime.isValidChatMessage
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface GhostChatStatus {
    data class Downloading(val percent: Int?) : GhostChatStatus
    data object Busy : GhostChatStatus
    data object TimedOut : GhostChatStatus
    data object Unavailable : GhostChatStatus
    data object GenerationFailed : GhostChatStatus
}

data class GhostChatUiState(
    val sessionId: Long? = null,
    val profile: GhostPersonaProfile? = null,
    val history: List<GhostReplyTurn> = emptyList(),
    val partner: Boolean = false,
    val isOpen: Boolean = false,
    val draft: String = "",
    val isGenerating: Boolean = false,
    val status: GhostChatStatus? = null
) {
    val visible get() = isOpen || isGenerating || status != null
}

internal val StageState.Ready.bothVisible get() = frame.sakura.visible && frame.kero.visible
internal val StageState.Ready.canChat
    get() = dialogueToken != null && switchPrompt == null && input == null && choices.values.all { it.isEmpty() }

/** Owned by StageViewModel. Only the main dispatcher mutates chat state or replaces jobs. */
class GhostChatController internal constructor(
    private val runtime: GhostRuntime,
    private val backend: GhostLlmBackend,
    private val scope: CoroutineScope
) {
    private val mutableState = MutableStateFlow(GhostChatUiState())
    val state = mutableState.asStateFlow()
    private var preparation: Job? = null
    private var generation: Job? = null

    init {
        scope.launch {
            runtime.state.collect { stage ->
                val ready = stage as? StageState.Ready
                val id = ready?.dialogueToken?.sessionId
                if (id != state.value.sessionId) {
                    preparation?.cancel()
                    preparation = null
                    generation?.cancel()
                    mutableState.value = GhostChatUiState(sessionId = id)
                } else if (ready != null) {
                    if (ready.switchPrompt != null || (!ready.canChat && state.value.isOpen)) dismiss()
                    if (!ready.bothVisible && state.value.partner) selectPartner(false)
                }
            }
        }
        scope.launch {
            backend.downloadState.collect { updateDownload(it) }
        }
    }

    fun open() {
        val stage = runtime.state.value as? StageState.Ready ?: return
        val session = stage.dialogueToken?.sessionId ?: return
        val chat = state.value
        if (!stage.canChat || chat.sessionId != session || chat.visible) return
        mutableState.value = chat.copy(isOpen = true)
        // Load speaker options while typing. SHIORI never needs to wait for this or start the model.
        if (chat.profile == null && preparation?.isActive != true) {
            preparation = scope.launch {
                try {
                    val profile = runtime.readChatGhost(session) { GhostPersonaExtractor.extractFromDirectory(it) }
                    mutableState.value = state.value.copy(profile = profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Logger.getLogger("GhostChat").warning("Speaker lookup failed: " + failure.javaClass.simpleName)
                }
            }
        }
    }

    fun edit(text: String) {
        if (state.value.isOpen) mutableState.value = state.value.copy(draft = text)
    }

    fun selectPartner(partner: Boolean) {
        val stage = runtime.state.value as? StageState.Ready ?: return
        val chat = state.value
        if (partner && (!chat.isOpen || chat.profile?.hasKero != true || !stage.bothVisible)) return
        mutableState.value = chat.copy(partner = partner)
    }

    fun dismiss() {
        generation?.cancel()
        mutableState.value = state.value.copy(isOpen = false, isGenerating = false, status = null)
    }

    internal fun onHostStop() {
        if (state.value.isGenerating || state.value.status != null) dismiss()
        backend.release()
    }

    fun submit(text: String) {
        val stage = runtime.state.value as? StageState.Ready ?: return
        val chat = state.value
        if (!chat.isOpen || !stage.canChat || stage.dialogueToken?.sessionId != chat.sessionId) return
        if (!isValidChatMessage(text)) return
        val submitted = chat.copy(isOpen = false, isGenerating = true, draft = text)
        mutableState.value = submitted
        generation = scope.launch {
            val result = try {
                communicate(stage, submitted, preparation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                state.value.copy(status = GhostChatStatus.GenerationFailed)
            }
            currentCoroutineContext().ensureActive()
            if (state.value.sessionId != chat.sessionId) return@launch
            mutableState.value = result.copy(isGenerating = false)
            updateDownload(backend.downloadState.value)
        }
    }

    private suspend fun communicate(
        stage: StageState.Ready,
        chat: GhostChatUiState,
        preparing: Job?
    ): GhostChatUiState {
        var shioriScript: String? = null
        var generated: GeneratedChatReply? = null
        var profile = chat.profile
        var status: GhostChatStatus? = null
        val outcome = runtime.submitCommunicate(
            checkNotNull(chat.sessionId), chat.draft,
            onShioriReply = { shioriScript = it }
        ) { context ->
            preparing?.join()
            val persona = state.value.profile ?: GhostPersonaExtractor.extractFromDirectory(context.ghostRoot)
            profile = persona
            currentCoroutineContext().ensureActive()
            try {
                backend.generateGhostReply(persona, chat, stage).also { generated = it }.script
            } catch (failure: ChatFailure) {
                status = failure.status
                null
            }
        }
        val current = state.value.copy(profile = profile ?: state.value.profile)
        val turn = when (outcome) {
            CommunicateOutcome.ShioriHandled -> stage.shioriTurn(chat.draft, checkNotNull(shioriScript))
            CommunicateOutcome.FallbackAccepted -> checkNotNull(generated).turn
            CommunicateOutcome.DiscardedStale -> return current
            else -> return current.copy(status = status ?: GhostChatStatus.GenerationFailed)
        }
        return current.copy(draft = "", history = (chat.history + turn).takeLast(3))
    }

    // Only a fallback that actually requested a download owns progress UI. SHIORI remains available.
    private fun updateDownload(download: NanoDownloadState) {
        val chat = state.value
        if (chat.status !is GhostChatStatus.Downloading) return
        val status = when (download) {
            is NanoDownloadState.Downloading -> GhostChatStatus.Downloading(download.percent)
            is NanoDownloadState.Ready -> null
            is NanoDownloadState.Failed -> GhostChatStatus.GenerationFailed
            NanoDownloadState.Unavailable -> GhostChatStatus.Unavailable
            else -> return
        }
        mutableState.value = chat.copy(status = status, isOpen = status == null)
    }
}
