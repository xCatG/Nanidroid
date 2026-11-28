package com.cattailsw.nanidroid.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GhostReplyPromptTest {
    private val profile = GhostPersonaProfile(
        ghostName = "The garden",
        sakuraName = "Robin",
        keroName = "Willow",
        craftman = null,
        availableSurfaces = emptySet(),
        samples = listOf(
            DialogueSample(listOf(DialogueBeat("sakura", "Good morning."), DialogueBeat("kero", "Hello.")))
        )
    )

    @Test
    fun activeCastControlsVoiceExamplesAndUserInputStaysInUserMessage() {
        val scene = "Robin is visiting Willow."
        val question = "Did you bring the watering can?"
        val prompt = profile.buildReplyPrompt(scene, question, "Willow")
        assertTrue(prompt.userMessage.contains("Speaking character: Willow"))
        assertTrue(prompt.userMessage.contains("Other character on stage: Robin"))
        assertTrue(prompt.userMessage.contains("Hello."))
        assertFalse(prompt.userMessage.contains("Good morning."))
        assertTrue(prompt.userMessage.contains(scene))
        assertTrue(prompt.userMessage.endsWith(question))
        assertFalse(prompt.systemInstruction.contains(question))
        assertFalse(profile.buildReplyPrompt(scene, question, "A visitor").userMessage.contains("Voice examples"))
    }

    @Test
    fun includesOnlyRecentAcceptedTurnsInChronologicalOrder() {
        val turns = (1..4).map { GhostReplyTurn("question $it", "Robin", "answer $it") }
        val context = profile.buildReplyPrompt("Today", "Hello?", history = turns).userMessage
        assertFalse(context.contains("question 1"))
        assertTrue(context.indexOf("answer 2") in 0 until context.indexOf("question 4"))
        assertTrue(context.indexOf("answer 4") in 0 until context.indexOf("Current user: Hello?"))
    }
}
