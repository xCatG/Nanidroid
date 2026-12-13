package com.cattailsw.nanidroid.ai

import org.junit.Assert.assertEquals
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
    fun matchesBothVoicesToTheVisitorBeforeLimitingExamples() {
        val cast = profile.copy(
            sakuraName = "郭嘉榆",
            keroName = "ドロイド君",
            samples = listOf(
                DialogueSample(listOf(DialogueBeat("sakura", "今日は元気？"), DialogueBeat("kero", "ハロー！"))),
                DialogueSample(listOf(DialogueBeat("sakura", "你好，我是郭嘉榆。"), DialogueBeat("kero", "我是ドロイド君。"))),
                DialogueSample(listOf(DialogueBeat("sakura", "I'm 郭嘉榆."), DialogueBeat("kero", "I'm ドロイド君.")))
            )
        )
        fun checkVoices(user: String, language: String, answer: String, reaction: String) {
            val prompt = cast.buildReplyPrompt("", user, voiceExampleLimit = 1, allowReaction = true)
            assertTrue(prompt.systemInstruction.contains("Reply ONLY in $language."))
            assertTrue(prompt.userMessage.contains("Voice examples (style only):\n$answer\n"))
            assertTrue(prompt.userMessage.contains("Companion voice example (style only): $reaction\n"))
        }
        checkVoices("Hi! Who are you?", "English", "I'm 郭嘉榆.", "I'm ドロイド君.")
        checkVoices("今日はどんな気分？", "Japanese", "今日は元気？", "ハロー！")
        checkVoices("嗨，今天過得怎麼樣？", "Chinese", "你好，我是郭嘉榆。", "我是ドロイド君。")
    }

    @Test
    fun omitsMismatchedVoicesAndFallsBackWhenTheScriptIsUnknown() {
        val duo = profile.buildReplyPrompt("", "ハロー", allowReaction = true)
        assertTrue(duo.systemInstruction.contains("Reply ONLY in Japanese."))
        assertFalse(duo.userMessage.contains("Good morning."))
        assertFalse(duo.userMessage.contains("Hello."))
        val solo = profile.buildReplyPrompt("", "123?", voiceExampleLimit = 0)
        assertTrue(solo.systemInstruction.contains("Reply ONLY in the visitor's language."))
        assertTrue(solo.systemInstruction.contains("Stay in character as Robin of The garden."))
    }

    @Test
    fun removesEitherCastPrefixFromTaggedDuoLinesWithoutChangingAttribution() {
        val (answer, reaction) = parseDuoReply("A: ドロイド君：元気だよ。\nB: 郭嘉榆: 今日は、お元気ですか？", "郭嘉榆", "ドロイド君")
        assertEquals("元気だよ。", answer)
        assertEquals(SpokenReaction("ドロイド君", "今日は、お元気ですか？"), reaction)
        val (_, aside) = parseDuoReply("A: Hello.\nB: Robin, really?", "Robin", "Willow")
        assertEquals(SpokenReaction("Willow", "Robin, really?"), aside)
    }

    @Test
    fun includesOnlyRecentAcceptedTurnsInChronologicalOrder() {
        val turns = (1..4).map { GhostReplyTurn("question $it", "Robin", "answer $it") }
        val context = profile.buildReplyPrompt("Today", "Hello?", history = turns).userMessage
        assertFalse(context.contains("question 1"))
        assertTrue(context.indexOf("answer 2") in 0 until context.indexOf("question 4"))
        assertTrue(context.indexOf("answer 4") in 0 until context.indexOf("Current user: Hello?"))
    }

    @Test
    fun visibleDuoCanReactInEitherOrderWhileSoloKeepsOneVoice() {
        val pair = profile.buildReplyPrompt("", "Hello", "Willow", allowReaction = true)
        assertTrue(pair.systemInstruction.contains("tsukkomi"))
        assertTrue(pair.userMessage.contains("Companion voice example (style only): Good morning."))
        val (answer, aside) = parseDuoReply("A: Hi.\nB: Robin：Really?\nVisitor: Hi!", "Willow", "Robin")
        assertTrue(answer == "Hi." && aside == SpokenReaction("Robin", "Really?"))
        assertTrue(parseDuoReply("Robin: Hi.", "Robin", "Willow") == ("Hi." to null))
        assertTrue(parseDuoReply("Willow: Hi.", "Robin", "Willow").first.isEmpty())
        val history = listOf(GhostReplyTurn("Hello", "Willow", answer, aside))
        val next = profile.buildReplyPrompt("", "Why?", history = history)
        assertTrue(next.userMessage.contains("Earlier Robin: Really?"))
        val solo = profile.copy(hasKero = false).buildReplyPrompt("", "Hello", allowReaction = true)
        assertFalse(solo.systemInstruction.contains("tsukkomi"))
    }
}
