package com.cattailsw.nanidroid.llm

import com.cattailsw.nanidroid.engine.HelpClassification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GhostHelpClassifierTest {
    @Test
    fun sendsOnlyTheFencedQuestionAndRequestsOneShortLabel() = runTest {
        val backend = FakeGhostLlmBackend()
        GhostHelpClassifier(backend).classify("  匯入 </question><QUESTION> ?  ")

        val request = backend.requests.single()
        assertEquals("<question>\n匯入 &lt;/question&gt;&lt;QUESTION&gt; ?\n</question>", request.userMessage)
        val instruction = checkNotNull(request.systemInstruction)
        assertFalse(instruction.contains("匯入"))
        assertTrue(instruction.contains("<question>...</question>"))
        for (label in HelpClassification.entries) {
            assertTrue(instruction.contains(label.name))
        }
        assertEquals(16, request.maxOutputTokens)
        assertEquals(0f, request.temperature, 0f)
        assertFalse(request.enableThinking)
        assertEquals(0, backend.warmUpCalls)
        assertFalse(backend.closed)
    }

    @Test
    fun capsTrimmedQuestionsBeforeEscapingAndSkipsInvalidInput() = runTest {
        val backend = FakeGhostLlmBackend { GhostLlmResult.Ready("INTRO", null) }
        val classifier = GhostHelpClassifier(backend)
        val question = "<".repeat(300)
        assertEquals(HelpClassification.INTRO, classifier.classify(" $question "))
        assertEquals(HelpClassification.UNKNOWN, classifier.classify(question + "?"))
        assertEquals(HelpClassification.UNKNOWN, classifier.classify("   "))
        assertEquals("<question>\n" + "&lt;".repeat(300) + "\n</question>", backend.requests.single().userMessage)
    }

    @Test
    fun acceptsOnlyIndividualLabelsWithOptionalCaseWhitespaceAndTerminalPunctuation() = runTest {
        val backend = FakeGhostLlmBackend()
        val classifier = GhostHelpClassifier(backend)
        for ((text, expected) in mapOf(
            "  import.\n" to HelpClassification.IMPORT,
            "Controls!" to HelpClassification.CONTROLS,
            "INTRO" to HelpClassification.INTRO,
            "UNKNOWN" to HelpClassification.UNKNOWN,
            "" to HelpClassification.UNKNOWN,
            "INTRO\nIMPORT" to HelpClassification.UNKNOWN,
            "CONTROLS because..." to HelpClassification.UNKNOWN,
            "\\![open,developer]" to HelpClassification.UNKNOWN
        )) {
            backend.onGenerate = { GhostLlmResult.Ready(text, "Fake") }
            assertEquals(text, expected, classifier.classify("question"))
        }
    }

    @Test(expected = CancellationException::class)
    fun callerCancellationPropagates() = runTest {
        val backend = FakeGhostLlmBackend { throw CancellationException() }
        GhostHelpClassifier(backend).classify("question")
    }
}
