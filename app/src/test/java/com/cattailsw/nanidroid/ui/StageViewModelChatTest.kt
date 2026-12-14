package com.cattailsw.nanidroid.ui

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.cattailsw.nanidroid.ai.SpokenReaction
import com.cattailsw.nanidroid.data.BootStateStore
import com.cattailsw.nanidroid.engine.ShioriEngine
import com.cattailsw.nanidroid.engine.ShioriEvent
import com.cattailsw.nanidroid.engine.ShioriReply
import com.cattailsw.nanidroid.ghost.BundledGhost
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import com.cattailsw.nanidroid.llm.FakeGhostLlmBackend
import com.cattailsw.nanidroid.llm.GhostLlmResult
import com.cattailsw.nanidroid.llm.NanoDownloadState
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.StageState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class StageViewModelChatTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val backend = FakeGhostLlmBackend()
    private val messages = mutableListOf<String>()
    private val store = ViewModelStore()
    private lateinit var factory: ViewModelProvider.Factory
    private lateinit var model: StageViewModel
    private val chat get() = model.chat
    private val state get() = chat.state.value
    private val ready get() = model.state.value as StageState.Ready
    private var response = ShioriReply(204)

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun shioriHandlesTheMessageWithoutCallingNanoAndItsReplyEntersHistory() = runTest {
        start()
        response = ShioriReply(200, """\1\_qGood morning, %username!\e""")
        send("Hello")
        assertEquals(listOf("Hello"), messages)
        assertEquals("Good morning, User!", ready.frame.kero.text)
        assertEquals("Kero", state.history.single().speaker)
        assertEquals("Good morning, User!", state.history.single().reply)
        assertTrue(backend.requests.isEmpty())
        assertEquals(0, backend.warmUpCalls)

        response = ShioriReply(204)
        send("What now?")
        assertTrue(backend.requests.single().userMessage.contains("Earlier Kero: Good morning, User!"))
    }

    @Test
    fun shioriKeepsEverySpeakerChangeInOneTurnForTheNextFallback() = runTest {
        start()
        response = ShioriReply(
            200,
            """\0Let me think.\1Any ideas?\0Meet me at the station.\1Look for the <A&B> sign.\e"""
        )
        send("Where should we meet?")
        val turn = state.history.single()
        assertEquals("Where should we meet?", turn.user)
        assertEquals(
            listOf(
                SpokenReaction("Sakura", "Let me think."),
                SpokenReaction("Kero", "Any ideas?"),
                SpokenReaction("Sakura", "Meet me at the station."),
                SpokenReaction("Kero", "Look for the <A&B> sign.")
            ),
            turn.lines
        )

        response = ShioriReply(204)
        send("Which station?")
        assertEquals(
            listOf(
                "Earlier user: Where should we meet?",
                "Earlier Sakura: Let me think.",
                "Earlier Kero: Any ideas?",
                "Earlier Sakura: Meet me at the station.",
                "Earlier Kero: Look for the &lt;A&amp;B&gt; sign.",
                "Current user: Which station?"
            ),
            backend.requests.single().userMessage.lines().dropWhile { !it.startsWith("Earlier ") }
        )
    }

    @Test
    fun silentShioriScriptKeepsTheUserMessageWithoutInventingSpeech() = runTest {
        start()
        response = ShioriReply(200, """\1\s[12]\e""")
        send("Smile!")
        assertEquals("", state.draft)
        assertTrue(state.history.single().lines.isEmpty())
        assertTrue(backend.requests.isEmpty())

        response = ShioriReply(204)
        send("Happy?")
        assertEquals(
            listOf("Earlier user: Smile!", "Current user: Happy?"),
            backend.requests.single().userMessage.lines().dropWhile { !it.startsWith("Earlier ") }
        )
    }

    @Test
    fun hiddenPartnerCannotBeSelectedOrPromptedForAReaction() = runTest {
        start()
        response = ShioriReply(200, """\1\s[-1]\0\_qAll alone.\e""")
        send("Where is Kero?")
        assertFalse(ready.frame.kero.visible)
        response = ShioriReply(204)
        chat.open()
        runCurrent()
        assertTrue(checkNotNull(state.profile).hasKero)
        chat.selectPartner(true)
        assertFalse(state.partner)
        send("Are you here?")
        assertFalse(backend.requests.single().userMessage.contains("A = "))
        assertEquals("Sakura", state.history.last().speaker)
    }

    @Test
    fun fallbackUsesCachedPersonaAndCompilesPartnerAndReactionWithTheirOwnExpressions() = runTest {
        start()
        backend.onGenerate = {
            assertEquals(listOf("Hi"), messages)
            GhostLlmResult.Ready("A: How nice!\nB: Agreed!", "Fake")
        }
        chat.open()
        runCurrent()
        val profile = checkNotNull(state.profile)
        assertTrue(profile.hasKero)
        chat.selectPartner(true)
        send("Hi")
        assertSame(profile, state.profile)
        assertEquals("Kero", state.history.single().speaker)
        assertEquals("Sakura", state.history.single().reaction?.speaker)
        assertTrue(backend.requests.single().userMessage.contains("A = Kero; B = Sakura"))
        advanceTimeBy(600)
        runCurrent()
        assertEquals("How nice!", ready.frame.kero.text)
        assertEquals(12, ready.frame.kero.surfaceId)
        advanceTimeBy(1_600)
        runCurrent()
        assertEquals("Agreed!", ready.frame.sakura.text)
        assertEquals(3, ready.frame.sakura.surfaceId)
    }

    @Test
    fun fallbackEscapesCommandsAndKeepsOnlyThreeAcceptedTurns() = runTest {
        start()
        backend.onGenerate = { GhostLlmResult.Ready("""\![open,inputbox,ask]""", null) }
        send("First")
        advanceTimeBy(1_200)
        runCurrent()
        assertNull(ready.input)
        assertEquals("""\![open,inputbox,ask]""", ready.frame.sakura.text)
        val profile = checkNotNull(state.profile)
        backend.onGenerate = { GhostLlmResult.Ready("Another answer", null) }
        for (n in 2..5) send("Turn $n")
        assertSame(profile, state.profile)
        assertEquals(listOf("Turn 3", "Turn 4", "Turn 5"), state.history.map { it.user })
        val prompt = backend.requests.last().userMessage
        assertFalse(prompt.contains("Earlier user: First"))
        assertTrue(prompt.contains("Earlier user: Turn 2"))
        assertEquals("", state.draft)
        assertFalse(state.visible)
    }

    @Test
    fun onlyTheActiveDownloadShowsProgressAndCompletionRestoresTheDraft() = runTest {
        start()
        backend.onGenerate = { GhostLlmResult.Downloading(null, "Fake") }
        send("Please reply")
        assertEquals(GhostChatStatus.Downloading(null), state.status)
        backend.downloadState.value = NanoDownloadState.Downloading(42, "Fake")
        runCurrent()
        assertEquals(GhostChatStatus.Downloading(42), state.status)
        backend.downloadState.value = NanoDownloadState.Ready("Fake")
        runCurrent()
        assertTrue(state.isOpen)
        assertEquals("Please reply", state.draft)
        assertNull(state.status)
        assertEquals(1, backend.requests.size)
        chat.dismiss()
        backend.downloadState.value = NanoDownloadState.Unavailable
        runCurrent()
        assertFalse(state.visible)
    }

    @Test
    fun errorsAreTypedAndDoNotConsumeTheDraftOrEnterHistory() = runTest {
        start()
        val cases = listOf(
            GhostLlmResult.Downloading(75, "Fake") to GhostChatStatus.Downloading(75),
            GhostLlmResult.Busy() to GhostChatStatus.Busy,
            GhostLlmResult.TimedOut() to GhostChatStatus.TimedOut,
            GhostLlmResult.Unavailable to GhostChatStatus.Unavailable,
            GhostLlmResult.Failed("private", false) to GhostChatStatus.GenerationFailed
        )
        for ((result, expected) in cases) {
            backend.onGenerate = { result }
            send("Try this")
            assertEquals(expected, state.status)
            assertEquals("Try this", state.draft)
            assertFalse(state.isGenerating)
            assertTrue(state.history.isEmpty())
            chat.dismiss()
            assertNull(state.status)
        }
    }

    @Test
    fun configurationChangeRetainsPendingReplyWithoutReleasingTheModel() = runTest {
        start()
        val reply = CompletableDeferred<GhostLlmResult>()
        backend.onGenerate = { reply.await() }
        send("Still there?")
        val pending = state
        assertTrue(pending.isGenerating)

        // A configuration change pauses the stage and reuses its store, skipping onHostStop().
        val original = model
        model.setResumed(false)
        runCurrent()
        model = acquireModel()
        model.start("en")
        model.setResumed(true)
        runCurrent()
        assertSame(original, model)
        assertEquals(pending, state)
        assertEquals(0, backend.releaseCalls)

        reply.complete(GhostLlmResult.Ready("Still here!", "Fake"))
        runCurrent()
        assertEquals("Still here!", state.history.single().reply)
        assertEquals(1, backend.requests.size)
    }

    @Test
    fun clearingViewModelCancelsItsWorkAndLeavesSharedBackendUsable() = runTest {
        start()
        var cancelled = false
        backend.onGenerate = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        send("Wait")
        assertTrue(state.isGenerating)
        store.clear()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(backend.closed)
        assertEquals(0, backend.releaseCalls)
        assertEquals(GhostLlmResult.Ready("", "Fake"), backend.warmUp())
    }

    @Test
    fun missingBackendStillAllowsShioriAndReportsUnavailableForFallback() = runTest {
        start { StageViewModel(it) }
        response = ShioriReply(200, """\0\_qWelcome!\e""")
        send("Hi")
        assertEquals("Welcome!", state.history.single().reply)
        response = ShioriReply(204)
        send("More")
        assertEquals(GhostChatStatus.Unavailable, state.status)
        assertEquals("More", state.draft)
        assertEquals(1, state.history.size)
    }

    @Test
    fun hostStopCancelsActualGenerationAndReleasesWithoutClosing() = runTest {
        start()
        var cancelled = false
        backend.onGenerate = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        send("Wait")
        assertTrue(state.isGenerating)
        assertEquals(1, backend.requests.size)
        model.onHostStop()
        runCurrent()
        assertTrue(cancelled)
        assertEquals(1, backend.releaseCalls)
        assertFalse(backend.closed)
        assertFalse(state.visible)
        assertTrue(state.history.isEmpty())
        backend.onGenerate = { GhostLlmResult.Ready("Welcome back!", "Fake") }
        send("Back")
        assertEquals("Welcome back!", state.history.single().reply)
    }

    @Test
    fun switchingGhostResetsProfileHistoryPartnerAndDraft() = runTest {
        start()
        val previous = state.sessionId
        send("First")
        assertTrue(checkNotNull(state.profile).hasKero)
        assertEquals(1, state.history.size)
        chat.open()
        chat.selectPartner(true)
        chat.edit("Unsent")
        model.selectGhost("other")
        runCurrent()
        assertEquals("other", ready.switchPrompt?.directoryId)
        assertFalse(state.visible)
        chat.open()
        assertFalse(state.isOpen)
        model.confirmSwitch()
        runCurrent()
        assertEquals("Other", ready.ghostName)
        assertNotEquals(previous, state.sessionId)
        assertEquals(GhostChatUiState(sessionId = ready.dialogueToken!!.sessionId), state)
        chat.open()
        runCurrent()
        assertEquals("Other", state.profile?.ghostName)
        assertFalse(checkNotNull(state.profile).hasKero)
    }

    private fun TestScope.send(text: String) {
        if (!state.isOpen) chat.open()
        chat.edit(text)
        chat.submit(text)
        runCurrent()
    }

    private fun acquireModel() = ViewModelProvider.create(store, factory)[StageViewModel::class]

    private suspend fun TestScope.start(
        createModel: (GhostRuntime) -> StageViewModel = { StageViewModel(it, ghostLlmBackend = backend) }
    ) {
        val master = folder.newFolder("ghost", "master")
        master.resolve("descript.txt").writeText("name,Test\nsakura.name,Sakura\nkero.name,Kero\n")
        master.resolve("content.txt").writeText("""OnTalk,\0\s[3]Greetings!\1\s[12]Good evening!\e""")
        val shell = folder.newFolder("shell", "master")
        for (id in listOf(0, 3, 10, 12)) shell.resolve("surface$id.png").createNewFile()
        val other = folder.newFolder("other", "ghost", "master")
        folder.newFolder("other", "shell", "master")
        other.resolve("en").mkdir()
        other.resolve("en/content.txt").writeText("")
        other.resolve("descript.txt").writeText("name,Other\nsakura.name,Mai\nkero.name,Kai\nshiori,Nanidroid\n")
        val runtime = GhostRuntime(
            loadGhost = {
                BundledGhost("nanidroid", "Test", "Sakura", "Kero", emptyMap(), "", ghostRoot = folder.root)
            },
            engineFactory = {
                object : ShioriEngine {
                    override suspend fun request(event: ShioriEvent): ShioriReply {
                        if (event.id != "OnCommunicate") return ShioriReply(204)
                        messages += event.references.last()
                        return response
                    }
                }
            },
            bootState = object : BootStateStore {
                override suspend fun recordActivation(directoryId: String) = true
                override suspend fun consumeOnboarding() = false
            },
            scope = backgroundScope,
            installedGhosts = InstalledGhostRepository(folder.root),
            ioDispatcher = StandardTestDispatcher(testScheduler),
            elapsedRealtime = { testScheduler.currentTime }
        )
        factory = viewModelFactory { initializer { createModel(runtime) } }
        model = acquireModel()
        model.start("en")
        model.setResumed(true)
        val chatState = chat.state
        runCurrent()
        assertEquals(ready.dialogueToken!!.sessionId, chatState.value.sessionId)
    }
}
