package com.cattailsw.nanidroid.llm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class GhostLlmRequest(
    val systemInstruction: String?,
    val promptPrefix: String = "",
    val userMessage: String,
    val maxOutputTokens: Int = 96,
    val temperature: Float = 0f,
    val enableThinking: Boolean = false
)

sealed interface GhostLlmResult {
    data class Ready(val text: String, val modelLabel: String?) : GhostLlmResult

    data class Downloading(val percent: Int?, val modelLabel: String?) : GhostLlmResult

    data class Busy(val retryable: Boolean = true) : GhostLlmResult

    data class TimedOut(val retryable: Boolean = true) : GhostLlmResult

    data object Unavailable : GhostLlmResult

    data class Failed(val message: String, val retryable: Boolean) : GhostLlmResult
}

/** Concurrent requests can return [GhostLlmResult.Busy] immediately while the model is in use. */
interface GhostLlmBackend {
    val downloadState: StateFlow<NanoDownloadState>

    /** Prepares the model without generating text. A successful warm-up returns Ready with empty text. */
    suspend fun warmUp(): GhostLlmResult

    suspend fun generate(request: GhostLlmRequest): GhostLlmResult

    /** Cancel outstanding work and free the client. A later request can acquire a fresh client. */
    fun release()

    /**
     * Cancels outstanding work. Interrupted and future calls return [GhostLlmResult.Unavailable]
     * to active callers. Cancellation of the caller itself still propagates.
     */
    fun close()
}

/** Hosts without an injected model can still use SHIORI without initializing ML Kit. */
internal object UnavailableGhostLlmBackend : GhostLlmBackend {
    override val downloadState = MutableStateFlow<NanoDownloadState>(NanoDownloadState.Unavailable).asStateFlow()

    override suspend fun warmUp() = GhostLlmResult.Unavailable
    override suspend fun generate(request: GhostLlmRequest) = GhostLlmResult.Unavailable
    override fun release() = Unit
    override fun close() = Unit
}
