package com.cattailsw.nanidroid.ai

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GhostReplyGenerationTest {
    private val persona = GhostPersonaProfile(
        "Test Ghost", "Hana", "Ren", null, emptySet(),
        listOf(DialogueSample(listOf(DialogueBeat("sakura", "Stock greeting."))))
    )

    @Test
    fun generatesSoloTurnWithInAppDefaults() = runTest {
        val result = persona.generateReply("Hello!", "Hana") { prompt, tokens ->
            assertEquals(96, tokens)
            assertTrue(prompt.userMessage.contains("Use the visitor's language unless they request another."))
            "  Good to see you!  "
        }
        assertEquals(GhostReplyTurn("Hello!", "Hana", "Good to see you!"), result.turn)
        assertFalse(result.retried)
        assertEquals(2, result.voiceExampleLimitUsed)
        assertEquals("  Good to see you!  ", result.rawReply)
        assertNull(result.firstRawReply)
        assertNull(result.turn.reaction)
    }

    @Test
    fun parsesDuoTurn() = runTest {
        val result = persona.generateReply("Hello!", "Hana", companion = "Ren") { prompt, _ ->
            assertTrue(prompt.userMessage.contains("A = Hana; B = Ren"))
            "**A:** Hello there.\nB: About time."
        }
        assertEquals("Hello there.", result.turn.reply)
        assertEquals(SpokenReaction("Ren", "About time."), result.turn.reaction)
    }

    @Test
    fun retriesCopiedAnswerOrReactionWithoutVoiceExamples() = runTest {
        for (copy in listOf("A: Stock greeting.", "A: Hello there.\nB: Stock greeting.")) {
            val prompts = mutableListOf<GhostReplyPrompt>()
            val result = persona.generateReply("Hello!", "Hana", companion = "Ren") { prompt, _ ->
                prompts += prompt
                if (prompts.size == 1) copy else "A: Welcome back."
            }
            assertEquals(2, prompts.size)
            assertTrue(prompts.first().userMessage.contains("Stock greeting."))
            assertFalse(result.prompt.userMessage.contains("Stock greeting."))
            assertEquals(prompts.last(), result.prompt)
            assertEquals(copy, result.firstRawReply)
            assertEquals("A: Welcome back.", result.rawReply)
            assertEquals("Welcome back.", result.turn.reply)
            assertEquals(0, result.voiceExampleLimitUsed)
            assertTrue(result.retried)
        }
    }

    @Test
    fun failsAfterBlankAndCopiedAttempts() {
        val failure = assertThrows(UnoriginalGhostReplyException::class.java) {
            runTest {
                val replies = listOf("  ", "Stock greeting.").iterator()
                persona.generateReply("Hello!", "Hana") { _, _ -> replies.next() }
            }
        }
        assertEquals("  ", failure.firstRawReply)
        assertEquals("Stock greeting.", failure.lastRawReply)
        assertFalse(failure.prompt.userMessage.contains("Stock greeting."))
        assertTrue(failure.retried)
        assertEquals("Nano could not produce an original reply for the selected character.", failure.message)
    }
}
