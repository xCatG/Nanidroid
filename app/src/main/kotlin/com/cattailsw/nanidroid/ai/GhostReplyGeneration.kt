package com.cattailsw.nanidroid.ai

import java.text.Normalizer

internal const val DEFAULT_GHOST_REPLY_CONTEXT = "Use the visitor's language unless they request another."
internal const val DEFAULT_GHOST_REPLY_TOKENS = 96
internal const val DEFAULT_GHOST_VOICE_EXAMPLES = 2

internal data class GhostReplyGeneration(
    val turn: GhostReplyTurn,
    val prompt: GhostReplyPrompt,
    val rawReply: String,
    val retried: Boolean,
    val voiceExampleLimitUsed: Int,
    val firstRawReply: String?
)

internal class UnoriginalGhostReplyException(
    val firstRawReply: String,
    val lastRawReply: String,
    val prompt: GhostReplyPrompt,
    val retried: Boolean
) : IllegalStateException("Nano could not produce an original reply for the selected character.")

internal suspend fun GhostPersonaProfile.generateReply(
    user: String,
    speaker: String,
    companion: String? = null,
    history: List<GhostReplyTurn> = emptyList(),
    context: String = DEFAULT_GHOST_REPLY_CONTEXT,
    maxOutputTokens: Int = DEFAULT_GHOST_REPLY_TOKENS,
    voiceExampleLimit: Int = DEFAULT_GHOST_VOICE_EXAMPLES,
    generate: suspend (GhostReplyPrompt, Int) -> String
): GhostReplyGeneration {
    suspend fun attempt(examples: Int, firstRawReply: String? = null): GhostReplyGeneration {
        val prompt = buildReplyPrompt(
            context, user, speaker, history, voiceExampleLimit = examples, allowReaction = companion != null
        )
        val raw = generate(prompt, maxOutputTokens)
        val trimmed = raw.trim()
        val (answer, reaction) = if (companion == null) trimmed to null else parseDuoReply(trimmed, speaker, companion)
        return GhostReplyGeneration(
            GhostReplyTurn(user, speaker, answer, reaction), prompt, raw, firstRawReply != null, examples, firstRawReply
        )
    }

    val visitorLine = user.normalizedForEcho()
    fun copied(line: String) = line.normalizedForEcho() == visitorLine ||
        samples.any { sample -> sample.beats.any { it.text.trim() == line } }
    fun valid(turn: GhostReplyTurn) = turn.reply.isNotBlank() && !copied(turn.reply) &&
        turn.reaction?.let { !copied(it.text) } != false

    val first = attempt(voiceExampleLimit)
    if (valid(first.turn)) return first
    val retry = attempt(0, firstRawReply = first.rawReply)
    if (!valid(retry.turn)) {
        throw UnoriginalGhostReplyException(first.rawReply, retry.rawReply, retry.prompt, retry.retried)
    }
    return retry
}

private val echoWhitespace = Regex("""\s+""")

private fun String.normalizedForEcho() = Normalizer.normalize(this, Normalizer.Form.NFKC)
    .trim().replace(echoWhitespace, " ")
