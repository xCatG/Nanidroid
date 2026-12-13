package com.cattailsw.nanidroid.llm

import kotlinx.coroutines.flow.StateFlow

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

interface GhostLlmBackend {
    val downloadState: StateFlow<NanoDownloadState>

    /** Prepares the model without generating text. A successful warm-up returns Ready with empty text. */
    suspend fun warmUp(): GhostLlmResult

    suspend fun generate(request: GhostLlmRequest): GhostLlmResult

    /** Cancels outstanding work. Further requests return Unavailable. */
    fun close()
}
