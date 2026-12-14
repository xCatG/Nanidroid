package com.cattailsw.nanidroid.ai

import com.cattailsw.nanidroid.runtime.SakuraScriptText
import com.cattailsw.nanidroid.runtime.ScriptPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationScriptTest {
    private val cast = GhostPersonaProfile(
        "Test", "Sakura", "Kero", null, setOf(0, 2, 10), emptyList(),
        sakuraSurfaces = listOf(SurfaceHint(2), SurfaceHint(99))
    )

    @Test
    fun holdsExpressionUntilNextBeatAndEndsAfterBalloonPause() {
        val script = compileConversationToSakuraScript(
            listOf(DialogueBeat("sakura", "A", 2), DialogueBeat("kero", "B", 2)), cast, 1
        )
        val player = ScriptPlayer(script)
        assertEquals(2, player.advanceBy(50).sakura.surfaceId)
        assertEquals("A", player.advanceBy(1199).sakura.text)
        assertEquals("", player.advanceBy(1).kero.text)
        val second = player.advanceBy(50)
        assertEquals("B", second.kero.text)
        assertEquals(10, second.kero.surfaceId)
        assertTrue(player.advanceBy(1199).kero.balloonVisible)
        assertTrue(player.advanceBy(1001).ended)
    }

    @Test
    fun modelCommandsWaitsChoicesAndMacrosRemainLiteral() {
        val output = """\![open,ghostexplorer]\_w[99999]\q[Yes,OnYes] %username 100%"""
        val script = compileConversationToSakuraScript(listOf(DialogueBeat("sakura", output)), cast)

        assertEquals("""\0\c\s[0]${SakuraScriptText.escape(output)}\_w[1200]\e""", script)
        val substituted = ScriptPlayer.substituteNames(script, mapOf("username" to "Visitor"))
        val frame = ScriptPlayer(substituted).advanceBy(50L * output.length)
        assertEquals(output, frame.sakura.text)
        assertTrue(frame.hostCommands.isEmpty())
        assertTrue(frame.sakura.choices.isEmpty())
    }

    @Test
    fun gatesSoloGhostAndRendersUntrustedSpeechLiterally() {
        val line = "test\\![open,inputbox]%"
        val script = compileConversationToSakuraScript(
            listOf(DialogueBeat("kero", "hidden"), DialogueBeat("other", "hidden"), DialogueBeat("sakura", line, 99)),
            cast.copy(hasKero = false), 1800
        )
        assertFalse(script.contains("hidden"))
        assertFalse(script.contains("s[99]"))
        assertTrue(script.contains("\\_w[1800]"))
        val frame = ScriptPlayer(script).advanceBy(50L * line.length)
        assertEquals(line, frame.sakura.text)
        assertTrue(frame.hostCommands.isEmpty())
    }
}
