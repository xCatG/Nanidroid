package com.cattailsw.nanidroid.ai

import com.cattailsw.nanidroid.runtime.SakuraScriptText

fun compileConversationToSakuraScript(
    beats: List<DialogueBeat>,
    profile: GhostPersonaProfile,
    minHoldMs: Int = 1200,
    preserveStageSurfaces: Boolean = false
): String = buildString {
    for (beat in beats) {
        val scope = when (beat.speaker) {
            "sakura" -> 0
            "kero" -> if (profile.hasKero) 1 else continue
            else -> continue
        }
        if (beat.text.isBlank()) continue
        append("\\").append(scope).append("\\c")
        val allowed = profile.allowedSurfaces(beat.speaker).intersect(profile.availableSurfaces)
        val surface = beat.surface?.takeIf { it in allowed }
            ?: profile.defaultSurface(beat.speaker)?.takeIf { it in allowed }
        if (!preserveStageSurfaces && surface != null) append("\\s[").append(surface).append(']')
        append(SakuraScriptText.escape(beat.text))
        append("\\_w[").append(minHoldMs.coerceAtLeast(1200)).append(']')
    }
    append("\\e")
}
