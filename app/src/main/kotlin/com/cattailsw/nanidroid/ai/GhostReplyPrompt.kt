package com.cattailsw.nanidroid.ai

import java.lang.Character.UnicodeScript

/** A completed interaction. Only actual user input and accepted dialogue belong here. */
data class GhostReplyTurn(
    val user: String,
    val speaker: String,
    val reply: String,
    val reaction: SpokenReaction? = null
)

data class SpokenReaction(val speaker: String, val text: String)

data class GhostReplyPrompt(val systemInstruction: String, val userMessage: String, val personaPrefix: String = "")

/** Builds one spoken reply for the active character. Scene and cast come from the caller. */
fun GhostPersonaProfile.buildReplyPrompt(
    scene: String,
    user: String,
    speaker: String = sakuraName,
    history: List<GhostReplyTurn> = emptyList(),
    voiceExampleLimit: Int = 2,
    allowReaction: Boolean = false
): GhostReplyPrompt {
    require(speaker.isNotBlank() && user.isNotBlank()) { "A speaker and a user message are required" }
    val scope = when (speaker) {
        sakuraName -> "sakura"
        keroName -> "kero".takeIf { hasKero }
        else -> null
    }
    val duo = allowReaction && hasKero && scope != null && sakuraName != keroName
    // A cast name can contain kana or Han characters even in an otherwise English line.
    val names = listOf(ghostName, sakuraName, keroName).filter(String::isNotBlank)
    fun languageOf(line: String) = inferLanguage(names.fold(line) { text, name -> text.replace(name, " ") })
    val language = languageOf(user) ?: inferLanguage(user)
    fun examplesFor(role: String?, limit: Int) = samples.asSequence().flatMap { it.beats.asSequence() }
        .filter { it.speaker == role }
        .map { it.text }
        .filter { it.length in 1..100 }
        .filter { languageOf(it) == language }
        .distinct().take(limit).toList()
    val persona = buildString {
        appendLine("Ghost: $ghostName")
        appendLine("Speaking character: $speaker")
        if (hasKero && scope != null && sakuraName != keroName) {
            val companion = if (scope == "sakura") keroName else sakuraName
            appendLine("Other character on stage: $companion")
            if (duo) appendLine("A = $speaker; B = $companion")
        }
        val examples = examplesFor(scope, voiceExampleLimit)
        if (examples.isNotEmpty()) {
            appendLine("Voice examples (style only):")
            examples.forEach { appendLine(it) }
        }
        if (duo && voiceExampleLimit > 0) {
            val companionRole = if (scope == "sakura") "kero" else "sakura"
            examplesFor(companionRole, 1).firstOrNull()?.let {
                appendLine("Companion voice example (style only): $it")
            }
        }
    }
    val context = buildString {
        append(persona)
        if (scene.isNotBlank()) appendLine("Current scene: $scene")
        for (turn in history.takeLast(3)) {
            appendLine("Earlier user: ${turn.user}")
            appendLine("Earlier ${turn.speaker}: ${turn.reply}")
            turn.reaction?.let { appendLine("Earlier ${it.speaker}: ${it.text}") }
        }
        append("Current user: $user")
    }
    val direction = "Reply ONLY in ${language ?: "the visitor's language"}. " +
        "Stay in character as $speaker of $ghostName. Never break character or claim to be an AI, assistant, or bot. "
    return GhostReplyPrompt(
        systemInstruction = direction + if (duo) {
            "Write a brief exchange. A answers the visitor first. " +
                "When the visitor is nosy, cheeky, or absurd, B chimes in with a short, witty " +
                "in-character tsukkomi. For ordinary questions the reply alone is fine. " +
                "Output A: followed by the answer, then optionally a new line B: followed by the comeback. " +
                "Write spoken words only. Omit B if silent. Keep the facts and each character's voice."
        } else "Write only the speaking character's next spoken line. " +
            "Answer the visitor as the character. Use the scene facts to answer or choose a concrete action. " +
            "If the facts already answer the question, give that answer instead of asking it back. " +
            "Respect corrections and distinguish the user from other characters. " +
            "When a necessary fact is unknown, ask for it. Do not invent the user's words.",
        userMessage = context,
        personaPrefix = persona
    )
}

private fun inferLanguage(text: String): String? {
    var hasHan = false
    var hasLatin = false
    for (codePoint in text.codePoints().iterator()) {
        when (UnicodeScript.of(codePoint)) {
            UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA -> return "Japanese"
            UnicodeScript.HAN -> hasHan = true
            UnicodeScript.LATIN -> hasLatin = true
            else -> Unit
        }
    }
    return when {
        hasHan -> "Chinese"
        hasLatin -> "English"
        else -> null
    }
}
