package com.cattailsw.nanidroid.ai

/** A completed interaction. Only actual user input and accepted dialogue belong here. */
data class GhostReplyTurn(val user: String, val speaker: String, val reply: String)

data class GhostReplyPrompt(val systemInstruction: String, val userMessage: String, val personaPrefix: String = "")

/** Builds one spoken reply for the active character. Scene and cast come from the caller. */
fun GhostPersonaProfile.buildReplyPrompt(
    scene: String,
    user: String,
    speaker: String = sakuraName,
    history: List<GhostReplyTurn> = emptyList(),
    voiceExampleLimit: Int = 2
): GhostReplyPrompt {
    require(speaker.isNotBlank() && user.isNotBlank()) { "A speaker and a user message are required" }
    val scope = when (speaker) {
        sakuraName -> "sakura"
        keroName -> "kero".takeIf { hasKero }
        else -> null
    }
    val examples = samples.asSequence().flatMap { it.beats.asSequence() }
        .filter { it.speaker == scope }
        .map { it.text }
        .filter { it.length in 1..100 }
        .distinct().take(voiceExampleLimit).toList()
    val persona = buildString {
        appendLine("Ghost: $ghostName")
        appendLine("Speaking character: $speaker")
        if (hasKero && scope != null && sakuraName != keroName) {
            val companion = if (scope == "sakura") keroName else sakuraName
            appendLine("Other character on stage: $companion")
        }
        if (examples.isNotEmpty()) {
            appendLine("Voice examples (style only):")
            examples.forEach { appendLine(it) }
        }
    }
    val context = buildString {
        append(persona)
        if (scene.isNotBlank()) appendLine("Current scene: $scene")
        for (turn in history.takeLast(3)) {
            appendLine("Earlier user: ${turn.user}")
            appendLine("Earlier ${turn.speaker}: ${turn.reply}")
        }
        append("Current user: $user")
    }
    return GhostReplyPrompt(
        systemInstruction = "Write only the speaking character's next spoken line in the language of the scene. " +
            "Answer the visitor as the character. Use the scene facts to answer or choose a concrete action. " +
            "If the facts already answer the question, give that answer instead of asking it back. " +
            "Respect corrections and distinguish the user from other characters. " +
            "When a necessary fact is unknown, ask for it. Do not invent the user's words.",
        userMessage = context,
        personaPrefix = persona
    )
}
