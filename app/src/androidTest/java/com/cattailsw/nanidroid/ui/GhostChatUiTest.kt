package com.cattailsw.nanidroid.ui

import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.cattailsw.nanidroid.R
import com.cattailsw.nanidroid.data.BootStateStore
import com.cattailsw.nanidroid.engine.ShioriEngine
import com.cattailsw.nanidroid.engine.ShioriEvent
import com.cattailsw.nanidroid.engine.ShioriReply
import com.cattailsw.nanidroid.ghost.BundledGhost
import com.cattailsw.nanidroid.ghost.SurfaceImageLoader
import com.cattailsw.nanidroid.llm.GhostLlmBackend
import com.cattailsw.nanidroid.llm.GhostLlmRequest
import com.cattailsw.nanidroid.llm.GhostLlmResult
import com.cattailsw.nanidroid.llm.NanoDownloadState
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.testing.OwnedFixtureDirectoryRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

class GhostChatUiTest {
    private val fixtures = OwnedFixtureDirectoryRule()
    private val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(fixtures).around(compose)

    @Test
    fun stageChatSelectsPartnerAndShowsLocalizedUnavailableDialog() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val master = fixtures.root.resolve("ghost/master")
        check(master.mkdirs())
        master.resolve("content.txt").writeText("""OnTalk,\0Good morning!\1Hello there!\e""")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val runtime = runtime(scope)
            val backend = UnavailableBackend()
            val chat = GhostChatController(runtime, backend, scope)
            runBlocking { runtime.start("en") }
            val loader = SurfaceImageLoader { ImageBitmap(120, 180) }
            compose.setContent {
                val stage by runtime.state.collectAsStateWithLifecycle()
                NanidroidTheme {
                    GhostStage(stage, loader, {}, {}, {}, chat = chat)
                }
            }
            compose.onNodeWithTag("chat-action").assertIsDisplayed().performClick()
            compose.waitUntil(5_000) { chat.state.value.profile != null }
            compose.onNodeWithTag("chat-sakura").assertIsSelected()
            compose.onNodeWithTag("chat-kero").assertIsNotSelected().performScrollTo().performClick()
            compose.onNodeWithTag("chat-kero").assertIsSelected()
            compose.onNodeWithTag("chat-sakura").assertIsNotSelected()
            compose.onNodeWithTag("ghost-input").performScrollTo().performTextInput("Hello")
            compose.onNodeWithText(context.getString(R.string.chat_send)).performClick()
            compose.waitUntil(5_000) { chat.state.value.status == GhostChatStatus.Unavailable }
            assertTrue(backend.prompt.contains("A = Kero; B = Sakura"))
            compose.onNodeWithText(context.getString(R.string.chat_unavailable)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.action_close)).performClick()
            compose.onNodeWithTag("chat-action").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    private fun runtime(scope: CoroutineScope) = GhostRuntime(
        loadGhost = {
            val surfaces = listOf(0, 10).associateWith { fixtures.root.resolve("surface$it.png") }
            BundledGhost("test", "Test", "Sakura", "Kero", surfaces, "", ghostRoot = fixtures.root)
        },
        engineFactory = {
            object : ShioriEngine {
                override suspend fun request(event: ShioriEvent) = ShioriReply(204)
            }
        },
        bootState = object : BootStateStore {
            override suspend fun recordActivation(directoryId: String) = true
            override suspend fun consumeOnboarding() = false
        },
        scope = scope
    )

    private class UnavailableBackend : GhostLlmBackend {
        override val downloadState = MutableStateFlow<NanoDownloadState>(NanoDownloadState.Idle)
        var prompt = ""

        override suspend fun generate(request: GhostLlmRequest): GhostLlmResult {
            prompt = request.userMessage
            downloadState.value = NanoDownloadState.Unavailable
            return GhostLlmResult.Unavailable
        }

        override suspend fun warmUp() = error("No speculative model call")
        override fun release() = Unit
        override fun close() = Unit
    }
}
