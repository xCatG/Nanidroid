package com.cattailsw.nanidroid.install

import com.cattailsw.nanidroid.runtime.ImportPromptResult

enum class ImportOrigin { STAGE, MANAGE_SPACE }

sealed interface ImportState {
    val origin: ImportOrigin? get() = null
    val attemptId: String? get() = null

    data object Idle : ImportState
    data class Picking(
        override val attemptId: String,
        override val origin: ImportOrigin = ImportOrigin.STAGE
    ) : ImportState
    data class Running(
        override val attemptId: String,
        override val origin: ImportOrigin = ImportOrigin.STAGE
    ) : ImportState
    data class Completed(
        override val attemptId: String,
        val outcome: ImportOutcome,
        val pendingDirectoryId: String? = null,
        val pendingPrompt: Boolean = false,
        val promptResult: ImportPromptResult? = null,
        override val origin: ImportOrigin = ImportOrigin.STAGE
    ) : ImportState
}
