package com.cattailsw.nanidroid.ai

/**
 * A single spoken utterance attributed to either `"sakura"` (main character) or `"kero"` (partner).
 */
data class DialogueBeat(
    val speaker: String,
    val text: String
)

/**
 * A multi-beat dialogue exchange extracted from a ghost's dictionaries.
 */
data class DialogueSample(
    val beats: List<DialogueBeat>
)

/**
 * Persona metadata and cleaned speech examples extracted from a ghost directory or `.nar` archive.
 */
data class GhostPersonaProfile(
    val ghostName: String,
    val sakuraName: String,
    val keroName: String,
    val craftman: String?,
    val availableSurfaces: Set<Int>,
    val samples: List<DialogueSample>
) {
    /**
     * Formats a structured `##` prompt prefix suitable for Gemma 4 E2B/E4B and ML Kit `PromptPrefix`,
     * strictly respecting [maxChars].
     *
     * Note: [maxChars] is a character budget (~1 token/char for CJK vs ~0.25 tokens/char for Latin).
     * When over budget, whole examples, optional profile lines, and rule lines are dropped cleanly
     * before any character-level fallback truncation.
     */
    fun toPromptPrefix(maxSamples: Int = 8, maxChars: Int = 1800): String {
        if (maxChars <= 0) return ""

        val safeGhost = sanitizeInline(ghostName)
        val safeSakura = sanitizeInline(sakuraName)
        val safeKero = sanitizeInline(keroName)
        val safeCraftman = craftman?.let(::sanitizeInline)?.takeIf { it.isNotEmpty() }

        val coreProfileLines = listOf(
            "## Character Profile",
            "- Ghost: $safeGhost",
            "- Sakura (speaker \"sakura\"): $safeSakura",
            "- Kero (speaker \"kero\"): $safeKero"
        )
        val authorLine = safeCraftman?.let { "- Author: $it" }
        val surfacesLine = if (availableSurfaces.isNotEmpty()) {
            "- Available surfaces: ${formatSurfaceRanges(availableSurfaces)}"
        } else {
            null
        }

        val ruleLines = buildList {
            add("## Rules")
            add("- Stay in character as $safeSakura (sakura) and $safeKero (kero).")
            add("- Use only speakers \"sakura\" or \"kero\" with short, natural dialogue beats.")
            if (availableSurfaces.isNotEmpty()) {
                add("- Only reference available surface IDs; avoid inventing missing surfaces.")
            }
            add("- Avoid repeating recent lines or generic assistant phrasing.")
        }

        // Try progressively leaner profile+rules combinations until they fit within maxChars.
        val profileVariants = buildList {
            add(coreProfileLines + listOfNotNull(authorLine, surfacesLine))
            if (surfacesLine != null) add(coreProfileLines + listOfNotNull(authorLine))
            add(coreProfileLines)
        }

        var chosenProfile = coreProfileLines.joinToString("\n")
        var chosenRules = ""
        for (variant in profileVariants) {
            val profileText = variant.joinToString("\n")
            val fullRulesText = ruleLines.joinToString("\n")
            val combined = "$profileText\n\n$fullRulesText"
            if (combined.length <= maxChars) {
                chosenProfile = profileText
                chosenRules = fullRulesText
                break
            }
        }

        if (chosenRules.isEmpty()) {
            // Try dropping trailing rule bullets cleanly while keeping core profile intact.
            for (keepRules in ruleLines.size downTo 2) {
                val rulesText = ruleLines.take(keepRules).joinToString("\n")
                val combined = "$chosenProfile\n\n$rulesText"
                if (combined.length <= maxChars) {
                    chosenRules = rulesText
                    break
                }
            }
        }

        if (chosenRules.isEmpty()) {
            return trimToBudget(chosenProfile, maxChars)
        }

        val selectedSamples = if (maxSamples > 0) samples.take(maxSamples) else emptyList()
        if (selectedSamples.isEmpty()) {
            return "$chosenProfile\n\n$chosenRules"
        }

        val examplesHeader = "## Speech Examples"
        val baseLength = chosenProfile.length + 2 + examplesHeader.length + 2 + chosenRules.length
        if (baseLength >= maxChars) {
            return "$chosenProfile\n\n$chosenRules"
        }

        val examplesBuilder = StringBuilder(examplesHeader)
        var remaining = maxChars - baseLength
        var addedCount = 0
        for (sample in selectedSamples) {
            val formatted = formatSample(addedCount + 1, sample)
            val needed = 1 + formatted.length
            if (needed <= remaining) {
                examplesBuilder.append('\n').append(formatted)
                remaining -= needed
                addedCount++
            }
        }

        return if (addedCount > 0) {
            "$chosenProfile\n\n$examplesBuilder\n\n$chosenRules"
        } else {
            "$chosenProfile\n\n$chosenRules"
        }
    }

    private fun formatSample(number: Int, sample: DialogueSample): String = buildString {
        sample.beats.forEachIndexed { beatIndex, beat ->
            if (beatIndex == 0) {
                append("$number. ${beat.speaker}: ${beat.text}")
            } else {
                append("\n   ${beat.speaker}: ${beat.text}")
            }
        }
    }

    private fun sanitizeInline(value: String): String =
        value.replace(Regex("[\r\n]+"), " ")
            .replace("##", "")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun trimToBudget(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 0) return ""
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return text.substring(0, end).trimEnd()
    }

    companion object {
        internal fun formatSurfaceRanges(surfaces: Set<Int>): String {
            val sorted = surfaces.sorted()
            if (sorted.isEmpty()) return ""
            val ranges = mutableListOf<String>()
            var start = sorted[0]
            var prev = sorted[0]
            for (i in 1 until sorted.size) {
                val cur = sorted[i]
                if (cur == prev + 1) {
                    prev = cur
                } else {
                    ranges += if (start == prev) "$start" else "$start-$prev"
                    start = cur
                    prev = cur
                }
            }
            ranges += if (start == prev) "$start" else "$start-$prev"
            return ranges.joinToString(", ")
        }
    }
}
