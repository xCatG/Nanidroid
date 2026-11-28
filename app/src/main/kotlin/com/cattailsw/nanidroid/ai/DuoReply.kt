package com.cattailsw.nanidroid.ai

/** Accept a lead reply and at most one explicitly attributed companion reaction. */
internal fun parseDuoReply(raw: String, lead: String, companion: String): Pair<String, SpokenReaction?> {
    val lines = raw.lineSequence().map(String::trim).filter(String::isNotEmpty).iterator()
    if (!lines.hasNext()) return "" to null

    fun utterance(line: String, name: String): String? {
        val plain = line.replace("**", "")
        val rest = plain.removePrefix(name).trimStart()
        if (!plain.startsWith(name) || rest.firstOrNull() !in listOf(':', '：')) return null
        return rest.drop(1).trim().removeSurrounding("「", "」").trim()
    }

    val first = lines.next()
    if (utterance(first, "B") != null || utterance(first, companion) != null) return "" to null
    val leadLine = utterance(first, "A") ?: first
    val answer = utterance(leadLine, lead) ?: leadLine
    if (answer.isBlank() || !lines.hasNext()) return answer to null
    val line = lines.next()
    val tagged = utterance(line, "B") ?: utterance(line, companion) ?: return answer to null
    val second = (utterance(tagged, companion) ?: tagged).takeIf {
        it.isNotBlank() && it != answer && it.lowercase() !in silentReactions
    }
    return answer to second?.let { SpokenReaction(companion, it) }
}

private val silentReactions = setOf("none", "(silence)", "[silence]", "(silent)", "（沈黙）", "…", "… …", "...")
