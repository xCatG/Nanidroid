package com.cattailsw.nanidroid.runtime

import java.io.File

internal const val MAX_CHAT_LENGTH = 500

internal fun isValidChatMessage(text: String) =
    text.length <= MAX_CHAT_LENGTH && text.isNotBlank() && ScriptInput.isAllowed(text)

/** Snapshot of the ghost that received OnCommunicate, captured on the runtime dispatcher. */
data class CommunicateContext(
    val sessionId: Long,
    val ghostName: String,
    val sakuraName: String,
    val keroName: String,
    val ghostRoot: File
)

sealed interface CommunicateFallbackReply {
    data class PlainText(val text: String) : CommunicateFallbackReply

    /** Only for authored scripts or compilers that already escape all untrusted text. */
    data class TrustedScript(val script: String) : CommunicateFallbackReply
}

internal fun CommunicateFallbackReply.toScript(): String? = when (this) {
    is CommunicateFallbackReply.PlainText -> text.takeIf { it.isNotBlank() }?.let {
        """\_q${SakuraScriptText.escape(it)}\e"""
    }
    is CommunicateFallbackReply.TrustedScript -> script.takeIf { it.isNotBlank() }
}

enum class CommunicateOutcome {
    ShioriHandled,

    /** Accepted by the normal playback queue, which may already be playing another script. */
    FallbackAccepted,
    Unhandled,
    Rejected,
    DiscardedStale,
    ShioriFailed
}
