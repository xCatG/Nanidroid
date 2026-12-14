package com.cattailsw.nanidroid.engine

import com.cattailsw.nanidroid.llm.FakeGhostLlmBackend
import com.cattailsw.nanidroid.llm.GhostHelpClassifier
import com.cattailsw.nanidroid.llm.GhostLlmResult
import com.cattailsw.nanidroid.runtime.HostUiCommand
import com.cattailsw.nanidroid.runtime.ScriptPlayer
import java.util.zip.ZipInputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInShioriHelpRoutingTest {
    private val backend = FakeGhostLlmBackend()
    private val prompt = BuiltInShiori.HelpPrompt(
        askLabel = "質問する",
        openGhostsLabel = "開啟幽靈管理",
        classify = GhostHelpClassifier(backend)::classify
    )
    private val help = ShioriEvent("OnNanidroidHelp")
    private val ask = ShioriEvent("OnNanidroidAsk")
    private val tap = ShioriEvent("OnMouseClick", listOf("1", "2", "0", "0"))
    private val input = ShioriEvent("OnUserInput", listOf("nanidroid-ask-help", "question"))

    private fun playback(reply: ShioriReply) = ScriptPlayer(checkNotNull(reply.value)).advanceBy(100_000)

    @Test
    fun askFromHelpOrTapRoutesOnlyToArchivedAnswersInAllThreeDictionaries() = runTest {
        val locales = mutableSetOf<String>()
        ZipInputStream(javaClass.getResourceAsStream("/nanidroid.zip")!!).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.name.endsWith("/content.txt")) continue
                locales += entry.name.split('/')[2]
                val content = zip.readBytes().toString(Charsets.UTF_8)
                val original = BuiltInShiori.bundled(content, true)
                val engine = BuiltInShiori.bundled(content, true, prompt)
                val menu = engine.request(help)
                assertEquals(menu, engine.request(tap))
                val choices = playback(menu).sakura.choices
                assertEquals(playback(original.request(help)).sakura.choices, choices.dropLast(1))
                assertEquals(prompt.askLabel, choices.last().label)
                assertEquals(ask, choices.last().event)
                val box = checkNotNull(playback(engine.request(choices.last().event)).input)
                assertEquals("nanidroid-ask-help", box.boxId)

                for ((label, target) in mapOf(
                    "INTRO" to "OnNanidroidIntro",
                    "CONTROLS" to "OnNanidroidInteractionHelp",
                    "IMPORT" to "OnNanidroidImportHelp",
                    "UNKNOWN" to "OnNanidroidHelp"
                )) {
                    backend.onGenerate = { GhostLlmResult.Ready(label, null) }
                    val reply = engine.request(ShioriEvent("OnUserInput", listOf(box.boxId, "question")))
                    val authored = engine.request(ShioriEvent(target))
                    if (label == "IMPORT") {
                        val answer = playback(reply).sakura
                        val expected = playback(authored).sakura
                        assertEquals(expected.text + "\n", answer.text)
                        assertEquals(expected.choices, answer.choices.dropLast(1))
                        val open = answer.choices.last()
                        assertEquals(prompt.openGhostsLabel, open.label)
                        val commands = playback(engine.request(open.event)).hostCommands
                        assertEquals(listOf(HostUiCommand.GhostExplorer), commands)
                    } else {
                        assertEquals(label, authored, reply)
                    }
                }
            }
        }
        assertEquals(setOf("en", "ja", "zh-TW"), locales)
        assertEquals(12, backend.requests.size)
    }

    @Test
    fun allNonReadyAndUnrecognizedResultsReturnTheAuthoredHelpMenuWithRetry() = runTest {
        val engine = BuiltInShiori.bundled(dictionary, true, prompt)
        val menu = engine.request(help)
        assertEquals("Help", playback(menu).sakura.text.trimEnd())
        assertEquals(ask, playback(menu).sakura.choices.last().event)
        for (result in listOf(
            GhostLlmResult.Unavailable,
            GhostLlmResult.Downloading(42, "Fake"),
            GhostLlmResult.Busy(),
            GhostLlmResult.TimedOut(),
            GhostLlmResult.Failed("private detail", false),
            GhostLlmResult.Ready("OnNanidroidOpenGhosts", null),
            GhostLlmResult.Ready("\\![open,developer]", null)
        )) {
            backend.onGenerate = { result }
            assertEquals(result.toString(), menu, engine.request(input))
        }
    }

    @Test
    fun invalidInputSkipsTheBackendAndMissingTopicsReturnHelp() = runTest {
        val engine = BuiltInShiori.bundled(dictionary, true, prompt)
        val menu = engine.request(help)
        for (question in listOf(" ", "x".repeat(301))) {
            assertEquals(menu, engine.request(input.copy(references = listOf("nanidroid-ask-help", question))))
        }
        assertEquals(menu, engine.request(input.copy(references = listOf("nanidroid-ask-help"))))
        assertTrue(backend.requests.isEmpty())
        backend.onGenerate = { GhostLlmResult.Ready("INTRO", null) }
        assertEquals(menu, engine.request(input))
    }

    @Test
    fun standardReleaseAndUnconfiguredEnginesKeepTheirDictionaryBehavior() = runTest {
        for (engine in listOf(
            BuiltInShiori(dictionary),
            BuiltInShiori.bundled(dictionary, true),
            BuiltInShiori.bundled(dictionary, false, prompt)
        )) {
            assertEquals(ShioriReply(200, "\\0Help\\e"), engine.request(help))
            assertEquals(ShioriReply(204), engine.request(ask))
            assertEquals(ShioriReply(200, "custom input"), engine.request(input))
        }
        val engine = BuiltInShiori.bundled(dictionary, true, prompt)
        assertEquals(ShioriReply(200, "custom input"), engine.request(input.copy(references = listOf("other", "q"))))
        assertEquals(ShioriReply(200, "\\1Tools\\e"), engine.request(tap))
        assertTrue(backend.requests.isEmpty())
    }

    private val dictionary = """
        OnNanidroidHelp,\0Help\e
        OnMouseClick@r3=0,\1Tools\e
        OnUserInput,custom input
        OnNanidroidOpenGhosts,\![open,ghostexplorer]\e
    """.trimIndent()
}
