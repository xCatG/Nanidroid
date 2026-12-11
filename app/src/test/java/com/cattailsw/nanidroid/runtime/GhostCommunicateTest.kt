package com.cattailsw.nanidroid.runtime

import com.cattailsw.nanidroid.data.BootStateStore
import com.cattailsw.nanidroid.engine.BuiltInShiori
import com.cattailsw.nanidroid.engine.ShioriEngine
import com.cattailsw.nanidroid.engine.ShioriEvent
import com.cattailsw.nanidroid.engine.ShioriReply
import com.cattailsw.nanidroid.ghost.BundledGhost
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class GhostCommunicateTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun shioriHandlesChatWithTheUserReferences() = runTest {
        val engine = RecordingEngine {
            if (it.id == "OnCommunicate") ShioriReply(200, """\_qGhost reply\e""") else ShioriReply(204)
        }
        val runtime = startRuntime(engine)

        val result = runtime.submitCommunicate(runtime.sessionId, "Hello, 世界") {
            error("Fallback called for a handled reply")
        }

        assertEquals(CommunicateOutcome.ShioriHandled, result)
        assertEquals(ShioriEvent("OnCommunicate", listOf("user", "Hello, 世界")), engine.events.last())
        assertEquals("Ghost reply", runtime.ready.frame.sakura.text)
    }

    @Test fun emptyShioriReplyUsesFallbackAndReportsItsSurfaceChange() = runTest {
        for (reply in listOf(ShioriReply(204), ShioriReply(200, ""), ShioriReply(200, "   "))) {
            val engine = RecordingEngine { if (it.id == "OnCommunicate") reply else ShioriReply(204) }
            val runtime = startRuntime(engine)
            var fallbackCalls = 0

            val result = runtime.submitCommunicate(runtime.sessionId, "Hello") {
                fallbackCalls++
                """\s[2]\_qFallback reply\e"""
            }

            assertEquals(CommunicateOutcome.FallbackAccepted, result)
            assertEquals(1, fallbackCalls)
            assertEquals("Fallback reply", runtime.ready.frame.sakura.text)
            assertEquals(2, runtime.ready.frame.sakura.surfaceId)
            assertEquals(listOf("2", "10"), engine.events.single { it.id == "OnSurfaceChange" }.references)
            runtime.close()
            runCurrent()
        }
    }

    @Test fun newerChatDiscardsSuspendedFallbackEvenWhenTheNewChatIsUnhandled() = runTest {
        val engine = RecordingEngine { ShioriReply(204) }
        val runtime = startRuntime(engine)
        val gate = CompletableDeferred<String>()
        val older = async { runtime.submitCommunicate(runtime.sessionId, "Older") { gate.await() } }
        runCurrent()
        assertFalse(older.isCompleted)

        assertEquals(CommunicateOutcome.Unhandled, runtime.submitCommunicate(runtime.sessionId, "Newer"))
        gate.complete("""\_qStale\e""")

        assertEquals(CommunicateOutcome.DiscardedStale, older.await())
        assertEquals("", runtime.ready.frame.sakura.text)
    }

    @Test fun newerTouchDiscardsSuspendedFallback() = runTest {
        val engine = RecordingEngine {
            if (it.id == "OnMouseClick") ShioriReply(200, """\_qTouched\e""") else ShioriReply(204)
        }
        val runtime = startRuntime(engine)
        val gate = CompletableDeferred<String>()
        val chat = async { runtime.submitCommunicate(runtime.sessionId, "Hello") { gate.await() } }
        runCurrent()
        assertFalse(chat.isCompleted)

        runtime.click(0, 0, 0)
        runCurrent()
        gate.complete("""\_qStale\e""")

        assertEquals(CommunicateOutcome.DiscardedStale, chat.await())
        assertEquals("Touched", runtime.ready.frame.sakura.text)
    }

    @Test fun timerRunsDuringFallbackAndOnlyNewDialogueSupersedesIt() = runTest {
        for (clockSpeaks in listOf(false, true)) {
            val engine = RecordingEngine {
                if (it.id == "OnSecondChange" && clockSpeaks) ShioriReply(200, """\_qClock\e""")
                else ShioriReply(204)
            }
            val runtime = startRuntime(engine)
            val gate = CompletableDeferred<String>()
            val chat = async { runtime.submitCommunicate(runtime.sessionId, "Hello") { gate.await() } }
            runCurrent()

            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, engine.events.count { it.id == "OnSecondChange" })
            assertFalse(chat.isCompleted)
            gate.complete("""\_qFallback\e""")

            val expected = if (clockSpeaks) CommunicateOutcome.DiscardedStale else CommunicateOutcome.FallbackAccepted
            assertEquals(expected, chat.await())
            assertEquals(if (clockSpeaks) "Clock" else "Fallback", runtime.ready.frame.sakura.text)
            runtime.close()
            runCurrent()
        }
    }

    @Test fun inputAndChoicePromptsRejectChatWithoutChangingTheStage() = runTest {
        for (script in listOf("""\![open,inputbox,ask]""", """\q[Choose,choice]\e""")) {
            val engine = RecordingEngine {
                if (it.id == "OnFirstBoot") ShioriReply(200, script) else ShioriReply(204)
            }
            val runtime = startRuntime(engine)
            val before = runtime.ready
            assertTrue(before.input != null || before.choices.isNotEmpty())

            val outcome = runtime.submitCommunicate(runtime.sessionId, "Hello") {
                error("Fallback called while a prompt was open")
            }

            assertEquals(CommunicateOutcome.Rejected, outcome)
            assertEquals(before, runtime.ready)
            assertFalse(engine.events.any { it.id == "OnCommunicate" })
        }
    }

    @Test fun switchPromptRejectsChatAndSwitchInvalidatesPendingFallback() = runTest {
        val root = folder.newFolder("ghosts")
        val master = File(root, "other/ghost/master")
        File(master, "en").mkdirs()
        File(root, "other/shell/master").mkdirs()
        File(master, "en/content.txt").writeText("""OnGhostChanged,\_qOther ghost\e""")
        File(master, "descript.txt").writeText("name,Other\r\nsakura.name,Other\r\nshiori,Nanidroid\r\n")
        val engine = RecordingEngine { ShioriReply(204) }
        val runtime = startRuntime(engine, InstalledGhostRepository(root))
        val oldSessionId = runtime.sessionId
        val gate = CompletableDeferred<String>()
        val chat = async { runtime.submitCommunicate(oldSessionId, "Pending") { gate.await() } }
        runCurrent()

        runtime.selectGhost("other")
        runCurrent()
        val prompt = runtime.ready.switchPrompt
        assertEquals("other", prompt?.directoryId)
        assertEquals(CommunicateOutcome.Rejected, runtime.submitCommunicate(oldSessionId, "During prompt"))
        assertEquals(prompt, runtime.ready.switchPrompt)
        runtime.confirmSwitch()
        runCurrent()
        assertEquals("Other", runtime.ready.ghostName)
        val afterSwitch = runtime.ready
        gate.complete("""\_qStale\e""")

        assertEquals(CommunicateOutcome.DiscardedStale, chat.await())
        assertEquals(CommunicateOutcome.Rejected, runtime.submitCommunicate(oldSessionId, "Old session"))
        assertEquals(afterSwitch, runtime.ready)
        assertEquals(listOf("user", "Pending"), engine.events.single { it.id == "OnCommunicate" }.references)
    }

    @Test fun builtInShioriUsesDictionaryEntryAndOtherwiseReturnsNoContent() = runTest {
        val event = ShioriEvent("OnCommunicate", listOf("user", "Hello"))
        assertEquals(ShioriReply(204), BuiltInShiori("").request(event))
        val configured = BuiltInShiori("""OnCommunicate,\_qDictionary reply\e""")
        assertEquals(ShioriReply(200, """\_qDictionary reply\e"""), configured.request(event))
    }

    private val GhostRuntime.ready get() = state.value as StageState.Ready
    private val GhostRuntime.sessionId get() = ready.dialogueToken!!.sessionId

    private suspend fun TestScope.startRuntime(
        engine: ShioriEngine,
        installedGhosts: InstalledGhostRepository? = null
    ): GhostRuntime = GhostRuntime(
        loadGhost = { BundledGhost("nanidroid", "Nanidroid", "Sakura", "Kero", emptyMap(), "") },
        engineFactory = { engine },
        bootState = object : BootStateStore {
            override suspend fun recordActivation(directoryId: String) = true
            override suspend fun consumeOnboarding() = false
        },
        scope = backgroundScope,
        installedGhosts = installedGhosts,
        ioDispatcher = StandardTestDispatcher(testScheduler),
        elapsedRealtime = { testScheduler.currentTime }
    ).also {
        it.start("en")
        it.setResumed(true)
        runCurrent()
    }

    private class RecordingEngine(private val answer: (ShioriEvent) -> ShioriReply) : ShioriEngine {
        val events = mutableListOf<ShioriEvent>()

        override suspend fun request(event: ShioriEvent): ShioriReply {
            events += event
            return answer(event)
        }
    }
}
