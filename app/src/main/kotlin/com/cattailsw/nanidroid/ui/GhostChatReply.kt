package com.cattailsw.nanidroid.ui

import com.cattailsw.nanidroid.ai.DialogueBeat
import com.cattailsw.nanidroid.ai.GhostPersonaExtractor
import com.cattailsw.nanidroid.ai.GhostPersonaProfile
import com.cattailsw.nanidroid.ai.GhostReplyTurn
import com.cattailsw.nanidroid.ai.SpokenReaction
import com.cattailsw.nanidroid.ai.compileConversationToSakuraScript
import com.cattailsw.nanidroid.ai.generateReply
import com.cattailsw.nanidroid.llm.GhostLlmBackend
import com.cattailsw.nanidroid.llm.GhostLlmRequest
import com.cattailsw.nanidroid.llm.GhostLlmResult
import com.cattailsw.nanidroid.runtime.CommunicateFallbackReply
import com.cattailsw.nanidroid.runtime.StageState

internal class ChatFailure(val status: GhostChatStatus) : Exception()

internal data class GeneratedChatReply(
    val turn: GhostReplyTurn,
    val script: CommunicateFallbackReply.TrustedScript
)

internal suspend fun GhostLlmBackend.generateGhostReply(
    persona: GhostPersonaProfile,
    chat: GhostChatUiState,
    stage: StageState.Ready
): GeneratedChatReply {
    val duo = stage.bothVisible && persona.hasKero
    val partner = duo && chat.partner
    val speaker = if (partner) stage.keroName else stage.sakuraName
    val other = if (partner) stage.sakuraName else stage.keroName
    val turn = persona.generateReply(
        user = chat.draft,
        speaker = speaker,
        companion = other.takeIf { duo && it != speaker },
        history = chat.history
    ) { prompt, tokens ->
        val request = GhostLlmRequest(
            systemInstruction = prompt.systemInstruction,
            userMessage = prompt.userMessage,
            maxOutputTokens = tokens
        )
        when (val result = generate(request)) {
            is GhostLlmResult.Ready -> result.text
            is GhostLlmResult.Downloading -> throw ChatFailure(GhostChatStatus.Downloading(result.percent))
            is GhostLlmResult.Busy -> throw ChatFailure(GhostChatStatus.Busy)
            is GhostLlmResult.TimedOut -> throw ChatFailure(GhostChatStatus.TimedOut)
            GhostLlmResult.Unavailable -> throw ChatFailure(GhostChatStatus.Unavailable)
            is GhostLlmResult.Failed -> throw ChatFailure(GhostChatStatus.GenerationFailed)
        }
    }.turn
    return GeneratedChatReply(turn, turn.toChatScript(persona, partner))
}

private val sentenceBoundary = Regex("""(?<=[。！？])(?=\S)|(?<=[.!?。！？])\s+""")

private fun GhostReplyTurn.toChatScript(
    persona: GhostPersonaProfile,
    partner: Boolean
): CommunicateFallbackReply.TrustedScript {
    fun beat(text: String, kero: Boolean): DialogueBeat {
        val palette = if (kero) persona.keroSurfaces else persona.sakuraSurfaces
        val surface = palette.firstOrNull { it.sampleText?.lastOrNull() == text.lastOrNull() }?.id
        return DialogueBeat(if (kero) "kero" else "sakura", text, surface)
    }
    val beats = buildList {
        sentenceBoundary.split(reply, limit = 2).forEach { add(beat(it, partner)) }
        reaction?.let { add(beat(it.text, !partner)) }
    }
    return CommunicateFallbackReply.TrustedScript(compileConversationToSakuraScript(beats, persona))
}

// Playback may still be showing an earlier script. Record spoken lines from the accepted reply.
internal fun StageState.Ready.shioriTurn(user: String, script: String): GhostReplyTurn {
    val beats = GhostPersonaExtractor.parseSakuraScriptToBeats(script)
    fun name(beat: DialogueBeat?) = if (beat?.speaker == "kero") keroName else sakuraName
    val first = beats.firstOrNull()
    val reaction = beats.getOrNull(1)?.let { SpokenReaction(name(it), it.text) }
    return GhostReplyTurn(user, name(first), first?.text.orEmpty(), reaction)
}
