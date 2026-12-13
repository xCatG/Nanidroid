package com.cattailsw.nanidroid.ai

/** A completed interaction. Only actual user input and accepted dialogue belong here. */
data class GhostReplyTurn(
    val user: String,
    val speaker: String,
    val reply: String,
    val reaction: SpokenReaction? = null
)

data class SpokenReaction(val speaker: String, val text: String)

data class GhostReplyPrompt(val systemInstruction: String, val userMessage: String, val personaPrefix: String = "")

internal const val VOICE_EXAMPLES_START = "<voice_examples>"
internal const val VOICE_EXAMPLES_END = "</voice_examples>"

// Escape data only when rendering it. Role lookup and copy detection need the original strings.
internal fun String.escapePromptText(): String = replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace('\r', ' ')
    .replace('\n', ' ')

/** Builds one spoken reply for the active character. Scene and cast come from the caller. */
fun GhostPersonaProfile.buildReplyPrompt(
    scene: String,
    user: String,
    speaker: String = sakuraName,
    history: List<GhostReplyTurn> = emptyList(),
    voiceExampleLimit: Int = DEFAULT_GHOST_VOICE_EXAMPLES,
    allowReaction: Boolean = false
): GhostReplyPrompt {
    require(speaker.isNotBlank() && user.isNotBlank()) { "A speaker and a user message are required" }
    val scope = when (speaker) {
        sakuraName -> "sakura"
        keroName -> "kero".takeIf { hasKero }
        else -> null
    }
    val duo = allowReaction && hasKero && scope != null && sakuraName != keroName
    fun StringBuilder.appendExamples(label: String, role: String, limit: Int) {
        val examples = samples.asSequence().flatMap { it.beats.asSequence() }
            .filter { it.speaker == role }
            .map { it.text }
            .filter { it.length in 1..100 }
            .distinct().take(limit).toList()
        if (examples.isEmpty()) return
        appendLine("$label (style only):")
        appendLine(VOICE_EXAMPLES_START)
        examples.forEach { appendLine(it.escapePromptText()) }
        appendLine(VOICE_EXAMPLES_END)
    }

    val persona = buildString {
        val safeSpeaker = speaker.escapePromptText()
        appendLine("Ghost: ${ghostName.escapePromptText()}")
        appendLine("Speaking character: $safeSpeaker")
        if (hasKero && scope != null && sakuraName != keroName) {
            val companion = (if (scope == "sakura") keroName else sakuraName).escapePromptText()
            appendLine("Other character on stage: $companion")
            if (duo) appendLine("A = $safeSpeaker; B = $companion")
        }
        if (scope != null && voiceExampleLimit > 0) {
            appendExamples("Voice examples", scope, voiceExampleLimit)
            if (duo) {
                val companionRole = if (scope == "sakura") "kero" else "sakura"
                appendExamples("Companion voice example", companionRole, 1)
            }
        }
    }
    val context = buildString {
        append(persona)
        if (scene.isNotBlank()) appendLine("Current scene: ${scene.escapePromptText()}")
        for (turn in history.takeLast(3)) {
            appendLine("Earlier user: ${turn.user}")
            appendLine("Earlier ${turn.speaker.escapePromptText()}: ${turn.reply}")
            turn.reaction?.let { appendLine("Earlier ${it.speaker.escapePromptText()}: ${it.text}") }
        }
        append("Current user: $user")
    }
    return GhostReplyPrompt(
        systemInstruction = if (duo) {
            "Write a brief exchange in the visitor's language. A answers the visitor first. " +
                "When the visitor is nosy, cheeky, or absurd, B chimes in with a short, witty " +
                "in-character tsukkomi. For ordinary questions the reply alone is fine. " +
                "Output A: followed by the answer, then optionally a new line B: followed by the comeback. " +
                "Write spoken words only. Omit B if silent. Keep the facts and each character's voice."
        } else "Write only the speaking character's next spoken line in the language of the scene. " +
            "Answer the visitor as the character. Use the scene facts to answer or choose a concrete action. " +
            "If the facts already answer the question, give that answer instead of asking it back. " +
            "Respect corrections and distinguish the user from other characters. " +
            "When a necessary fact is unknown, ask for it. Do not invent the user's words.",
        userMessage = context,
        personaPrefix = persona
    )
}
