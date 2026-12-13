package com.cattailsw.nanidroid.runtime

import com.cattailsw.nanidroid.data.BootStateStore
import com.cattailsw.nanidroid.engine.BuiltInShiori
import com.cattailsw.nanidroid.engine.NativeAvailability
import com.cattailsw.nanidroid.engine.NativeKind
import com.cattailsw.nanidroid.engine.NativeLease
import com.cattailsw.nanidroid.engine.NativeLoadResult
import com.cattailsw.nanidroid.engine.NativeShutdownResult
import com.cattailsw.nanidroid.engine.NativeUnloadResult
import com.cattailsw.nanidroid.engine.ShioriEngine
import com.cattailsw.nanidroid.engine.ShioriEvent
import com.cattailsw.nanidroid.engine.ShioriReply
import com.cattailsw.nanidroid.ghost.BundledGhost
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import com.cattailsw.nanidroid.runtime.CommunicateFallbackReply.PlainText
import com.cattailsw.nanidroid.runtime.CommunicateFallbackReply.TrustedScript
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        for (reply in listOf(ShioriReply(204), ShioriReply(200), ShioriReply(200, ""), ShioriReply(200, "   "))) {
            val engine = RecordingEngine { if (it.id == "OnCommunicate") reply else ShioriReply(204) }
            val runtime = startRuntime(engine)
            val contexts = mutableListOf<CommunicateContext>()

            val result = runtime.submitCommunicate(runtime.sessionId, "Hello") {
                contexts += it
                TrustedScript("""\s[2]\_qFallback reply\e""")
            }

            assertEquals(CommunicateOutcome.FallbackAccepted, result)
            assertEquals(
                CommunicateContext(runtime.sessionId, "Nanidroid", "Sakura", "Kero", folder.root),
                contexts.single()
            )
            assertEquals("Fallback reply", runtime.ready.frame.sakura.text)
            assertEquals(2, runtime.ready.frame.sakura.surfaceId)
            assertEquals(listOf("2", "10"), engine.events.single { it.id == "OnSurfaceChange" }.references)
            runtime.close()
            runCurrent()
        }
    }

    @Test fun plainTextCannotExecuteCommandsChoicesOrNameMacros() = runTest {
        val runtime = startRuntime()
        val text = """\![open,ghostexplorer]\q[Yes,OnYes]\![open,inputbox,ask]%selfname\e"""

        val result = runtime.submitCommunicate(runtime.sessionId, "Hello") { PlainText(text) }

        assertEquals(CommunicateOutcome.FallbackAccepted, result)
        assertEquals(text, runtime.ready.frame.sakura.text)
        assertNull(runtime.ready.hostUiRequest)
        assertNull(runtime.ready.input)
        assertTrue(runtime.ready.choices.values.all { it.isEmpty() })
    }

    @Test fun missingOrBlankFallbackLeavesTheStageAlone() = runTest {
        val runtime = startRuntime()
        val before = runtime.ready
        assertEquals(CommunicateOutcome.Unhandled, runtime.submitCommunicate(runtime.sessionId, "Hello"))
        for (reply in listOf(null, PlainText(" "), TrustedScript(""))) {
            val result = runtime.submitCommunicate(runtime.sessionId, "Hello") { reply }
            assertEquals(CommunicateOutcome.Unhandled, result)
        }
        assertEquals(before, runtime.ready)
    }

    @Test fun invalidInputDoesNotReachShioriAndExactlyFiveHundredCharactersAreAllowed() = runTest {
        val engine = RecordingEngine()
        val runtime = startRuntime(engine)
        for (text in listOf("", " 　", "a\nb", "a\u0000", "a\u2028", "x".repeat(501))) {
            val result = runtime.submitCommunicate(runtime.sessionId, text) { error("Unexpected fallback") }
            assertEquals(CommunicateOutcome.Rejected, result)
        }
        assertFalse(engine.events.any { it.id == "OnCommunicate" })
        val limit = "x".repeat(500)
        assertEquals(CommunicateOutcome.Unhandled, runtime.submitCommunicate(runtime.sessionId, limit))
        assertEquals(listOf("user", limit), engine.events.last().references)
    }

    @Test fun timerTalkDuringSlowFallbackPlaysFirstWithoutDroppingChat() = runTest {
        var seconds = 0
        val engine = RecordingEngine {
            if (it.id == "OnSecondChange" && ++seconds == 6) ShioriReply(200, """\_qClock\e""")
            else ShioriReply(204)
        }
        val runtime = startRuntime(engine)
        val gate = CompletableDeferred<Unit>()
        val chat = async {
            runtime.submitCommunicate(runtime.sessionId, "Hello") {
                gate.await()
                PlainText("Fallback")
            }
        }
        runCurrent()
        advanceTimeBy(6_500)
        runCurrent()
        assertEquals(6, seconds)
        assertFalse(chat.isCompleted)
        assertEquals("Clock", runtime.ready.frame.sakura.text)

        gate.complete(Unit)
        runCurrent()
        assertTrue(chat.isCompleted)
        assertEquals(CommunicateOutcome.FallbackAccepted, chat.await())
        assertEquals("Clock", runtime.ready.frame.sakura.text)
        advanceTimeBy(500)
        runCurrent()
        assertEquals("Fallback", runtime.ready.frame.sakura.text)
        assertTrue(runtime.ready.frame.sakura.balloonVisible)
    }

    @Test fun inputAndChoicePromptsRejectChatWithoutChangingTheStage() = runTest {
        for (script in prompts) {
            val engine = RecordingEngine {
                if (it.id == "OnFirstBoot") ShioriReply(200, script) else ShioriReply(204)
            }
            val runtime = startRuntime(engine)
            val before = runtime.ready
            assertTrue(before.input != null || before.choices.values.any { it.isNotEmpty() })

            val outcome = runtime.submitCommunicate(runtime.sessionId, "Hello") {
                error("Fallback called while a prompt was open")
            }

            assertEquals(CommunicateOutcome.Rejected, outcome)
            assertEquals(before, runtime.ready)
            assertFalse(engine.events.any { it.id == "OnCommunicate" })
            runtime.close()
            runCurrent()
        }
    }

    @Test fun newerUnhandledChatCancelsOlderFallback() = runTest {
        val runtime = startRuntime()
        assertSuperseded(runtime) {
            assertEquals(CommunicateOutcome.Unhandled, runtime.submitCommunicate(runtime.sessionId, "Newer"))
        }
        assertEquals("", runtime.ready.frame.sakura.text)
    }

    @Test fun touchCancelsFallbackAndPlaysTouchReply() = runTest {
        val runtime = startRuntime(
            RecordingEngine {
                if (it.id == "OnMouseClick") ShioriReply(200, """\_qTouched\e""") else ShioriReply(204)
            }
        )
        assertSuperseded(runtime) { runtime.click(0, 0, 0) }
        assertEquals("Touched", runtime.ready.frame.sakura.text)
    }

    @Test fun touchBetweenFallbackCompletionAndDeliveryStillDiscardsChat() = runTest {
        val order = mutableListOf<String>()
        val runtime = startRuntime(
            RecordingEngine {
                if (it.id == "OnMouseClick") order += "touch"
                ShioriReply(204)
            }
        )
        val gate = CompletableDeferred<Unit>()
        val chat = async {
            runtime.submitCommunicate(runtime.sessionId, "Hello") {
                gate.await()
                order += "fallback"
                PlainText("Stale")
            }
        }
        runCurrent()

        // Queue the touch after the IO continuation, but before await resumes on the runtime.
        gate.complete(Unit)
        runtime.click(0, 0, 0)
        runCurrent()

        assertEquals(listOf("fallback", "touch"), order)
        assertEquals(CommunicateOutcome.DiscardedStale, chat.await())
        assertEquals("", runtime.ready.frame.sakura.text)
    }

    @Test fun openingInteractionDuringFallbackCancelsIt() = runTest {
        for (script in prompts) {
            val runtime = startRuntime(
                RecordingEngine {
                    if (it.id == "OnSecondChange") ShioriReply(200, script) else ShioriReply(204)
                }
            )
            assertSuperseded(runtime) { advanceTimeBy(1_000) }
            assertTrue(runtime.ready.input != null || runtime.ready.choices.values.any { it.isNotEmpty() })
            runtime.close()
            runCurrent()
        }
    }

    @Test fun switchCancelsChatAndNewContextBelongsToTheInstalledGhost() = runTest {
        val engine = RecordingEngine()
        val runtime = startRuntime(engine, otherGhost())
        val oldSessionId = runtime.sessionId
        assertSuperseded(runtime) {
            runtime.selectGhost("other")
            runCurrent()
            val prompt = runtime.ready.switchPrompt
            assertEquals("other", prompt?.directoryId)
            assertEquals(CommunicateOutcome.Rejected, runtime.submitCommunicate(oldSessionId, "During prompt"))
            assertEquals(prompt, runtime.ready.switchPrompt)
            runtime.confirmSwitch()
        }
        assertEquals("Other", runtime.ready.ghostName)
        val afterSwitch = runtime.ready
        assertEquals(CommunicateOutcome.Rejected, runtime.submitCommunicate(oldSessionId, "Old session"))
        assertEquals(afterSwitch, runtime.ready)
        assertEquals(listOf("user", "Pending"), engine.events.single { it.id == "OnCommunicate" }.references)

        val expected = CommunicateContext(
            runtime.sessionId, "Other", "Alpha", "Beta", folder.root.resolve("other").canonicalFile
        )
        val outcome = runtime.submitCommunicate(runtime.sessionId, "Hello") {
            assertEquals(expected, it)
            PlainText("New")
        }
        assertEquals(CommunicateOutcome.FallbackAccepted, outcome)
        assertEquals("New", runtime.ready.frame.sakura.text)
    }

    @Test fun offeringAndDismissingSwitchStillCancelsFallback() = runTest {
        val runtime = startRuntime(installed = otherGhost())
        assertSuperseded(runtime) {
            assertEquals(ImportPromptResult.Shown, runtime.offerImportedGhost("other"))
            runtime.dismissSwitch()
        }
        assertNull(runtime.ready.switchPrompt)
        assertEquals("Nanidroid", runtime.ready.ghostName)
        assertEquals(CommunicateOutcome.Unhandled, runtime.submitCommunicate(runtime.sessionId, "Next"))
    }

    @Test fun dismissingSwitchCannotReviveASuspendedShioriReply() = runTest {
        val gate = CompletableDeferred<ShioriReply>()
        val engine = RecordingEngine { if (it.id == "OnCommunicate") gate.await() else ShioriReply(204) }
        val runtime = startRuntime(engine, otherGhost())
        val chat = async { runtime.submitCommunicate(runtime.sessionId, "Hello") }
        runCurrent()
        assertEquals("OnCommunicate", engine.events.last().id)
        assertEquals(ImportPromptResult.Shown, runtime.offerImportedGhost("other"))
        runtime.dismissSwitch()
        runCurrent()
        assertNull(runtime.ready.switchPrompt)

        gate.complete(ShioriReply(200, """\_qStale\e"""))
        assertEquals(CommunicateOutcome.DiscardedStale, chat.await())
        assertEquals("", runtime.ready.frame.sakura.text)
    }

    @Test fun closeCancelsFallback() = runTest {
        val runtime = startRuntime()
        assertSuperseded(runtime) { runtime.close() }
        assertEquals(StageState.Finished, runtime.state.value)
    }

    @Test fun newerChatSupersedesSuspendedShioriBeforePlaybackOrFallback() = runTest {
        for (reply in listOf(ShioriReply(200, """\_qStale\e"""), ShioriReply(204))) {
            val gate = CompletableDeferred<ShioriReply>()
            val engine = RecordingEngine {
                if (it.id == "OnCommunicate" && it.references.last() == "Older") gate.await()
                else ShioriReply(204)
            }
            val runtime = startRuntime(engine)
            val older = async {
                runtime.submitCommunicate(runtime.sessionId, "Older") { error("Stale fallback") }
            }
            runCurrent()
            assertFalse(older.isCompleted)
            assertEquals("OnCommunicate", engine.events.last().id)
            assertEquals(CommunicateOutcome.Unhandled, runtime.submitCommunicate(runtime.sessionId, "Newer"))
            gate.complete(reply)
            assertEquals(CommunicateOutcome.DiscardedStale, older.await())
            assertEquals("", runtime.ready.frame.sakura.text)
            runtime.close()
            runCurrent()
        }
    }

    @Test fun shioriErrorsDoNotInvokeFallback() = runTest {
        val engine = RecordingEngine {
            when {
                it.id != "OnCommunicate" -> ShioriReply(204)
                it.references.last() == "Throw" -> error("Chat failure")
                else -> ShioriReply(500, """\_qError\e""")
            }
        }
        val runtime = startRuntime(engine)
        for (text in listOf("Status", "Throw")) {
            val result = runtime.submitCommunicate(runtime.sessionId, text) { error("Unexpected fallback") }
            assertEquals(CommunicateOutcome.ShioriFailed, result)
            assertEquals("", runtime.ready.frame.sakura.text)
        }
        assertEquals("Chat failure", runtime.ready.activationError)
    }

    @Test fun quarantineRecoveryReportsShioriFailureEvenAfterSessionReplacement() = runTest {
        val runtime = startRuntime(installed = otherGhost("satori.dll"))
        runtime.selectGhost("other")
        runCurrent()
        runtime.confirmSwitch()
        runCurrent()
        assertEquals("Other", runtime.ready.ghostName)

        val result = runtime.submitCommunicate(runtime.sessionId, "Hello") { error("Unexpected fallback") }

        assertEquals(CommunicateOutcome.ShioriFailed, result)
        assertEquals("Nanidroid", runtime.ready.ghostName)
        assertEquals("Quarantined", runtime.ready.activationError)
    }

    @Test fun callerCancellationReachesFallbackAndIsRethrown() = runTest {
        val runtime = startRuntime()
        var started = false
        var rethrown = false
        val chat = async {
            try {
                runtime.submitCommunicate(runtime.sessionId, "Hello") {
                    started = true
                    awaitCancellation()
                }
            } catch (cancelled: CancellationException) {
                rethrown = true
                throw cancelled
            }
        }
        runCurrent()
        assertTrue(started)
        chat.cancelAndJoin()
        assertTrue(rethrown)
        assertEquals(CommunicateOutcome.Unhandled, runtime.submitCommunicate(runtime.sessionId, "Next"))
    }

    @Test fun builtInShioriUsesDictionaryEntryAndOtherwiseReturnsNoContent() = runTest {
        val event = ShioriEvent("OnCommunicate", listOf("user", "Hello"))
        assertEquals(ShioriReply(204), BuiltInShiori("").request(event))
        val configured = BuiltInShiori("""OnCommunicate,\_qDictionary reply\e""")
        assertEquals(ShioriReply(200, """\_qDictionary reply\e"""), configured.request(event))
    }

    private val prompts = listOf("""\![open,inputbox,ask]""", """\q[Choose,choice]\e""")
    private val GhostRuntime.ready get() = state.value as StageState.Ready
    private val GhostRuntime.sessionId get() = ready.dialogueToken!!.sessionId

    private suspend fun TestScope.assertSuperseded(runtime: GhostRuntime, interrupt: suspend () -> Unit) {
        var started = false
        var cancelled = false
        val pending = async {
            runtime.submitCommunicate(runtime.sessionId, "Pending") {
                started = true
                try {
                    awaitCancellation()
                } catch (cause: CancellationException) {
                    cancelled = true
                    throw cause
                }
            }
        }
        runCurrent()
        assertTrue(started)
        assertFalse(pending.isCompleted)
        interrupt()
        runCurrent()
        assertTrue("Runtime must cancel the fallback", cancelled)
        assertTrue(pending.isCompleted)
        assertEquals(CommunicateOutcome.DiscardedStale, pending.await())
    }

    private fun otherGhost(shiori: String = "Nanidroid"): InstalledGhostRepository {
        val master = folder.root.resolve("other/ghost/master")
        master.resolve("en").mkdirs()
        folder.root.resolve("other/shell/master").mkdirs()
        master.resolve("en/content.txt").writeText("")
        master.resolve("descript.txt").writeText("name,Other\nsakura.name,Alpha\nkero.name,Beta\nshiori,$shiori\n")
        return InstalledGhostRepository(folder.root)
    }

    private suspend fun TestScope.startRuntime(
        engine: ShioriEngine = RecordingEngine(),
        installed: InstalledGhostRepository? = null
    ): GhostRuntime = GhostRuntime(
        loadGhost = {
            BundledGhost("nanidroid", "Nanidroid", "Sakura", "Kero", emptyMap(), "", ghostRoot = folder.root)
        },
        engineFactory = { engine },
        bootState = object : BootStateStore {
            override suspend fun recordActivation(directoryId: String) = true
            override suspend fun consumeOnboarding() = false
        },
        scope = backgroundScope,
        installedGhosts = installed,
        nativeHost = QuarantiningPort(),
        ioDispatcher = StandardTestDispatcher(testScheduler),
        elapsedRealtime = { testScheduler.currentTime }
    ).also {
        it.start("en")
        it.setResumed(true)
        runCurrent()
    }

    private class RecordingEngine(
        private val answer: suspend (ShioriEvent) -> ShioriReply = { ShioriReply(204) }
    ) : ShioriEngine {
        val events = mutableListOf<ShioriEvent>()

        override suspend fun request(event: ShioriEvent): ShioriReply {
            events += event
            return answer(event)
        }
    }

    private class QuarantiningPort : NativePort {
        override val availability = MutableStateFlow(NativeAvailability.Available)

        override suspend fun load(kind: NativeKind, directory: File, libraryName: String): NativeLoadResult {
            availability.value = NativeAvailability.Occupied
            return NativeLoadResult.Loaded(NativeLease(1))
        }

        override suspend fun request(lease: NativeLease, event: ShioriEvent): ShioriReply {
            if (event.id == "OnCommunicate") {
                availability.value = NativeAvailability.Quarantined
                error("Quarantined")
            }
            return ShioriReply(204)
        }

        override suspend fun unload(lease: NativeLease): NativeUnloadResult = error("Unexpected unload")

        override suspend fun shutdown(
            lease: NativeLease, notifyDestroy: Boolean, timeoutMillis: Long
        ): NativeShutdownResult = error("Unexpected shutdown")
    }
}
