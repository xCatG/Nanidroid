package com.cattailsw.nanidroid.install

import androidx.lifecycle.SavedStateHandle
import com.cattailsw.nanidroid.data.BootStateStore
import com.cattailsw.nanidroid.engine.ShioriEngine
import com.cattailsw.nanidroid.engine.ShioriEvent
import com.cattailsw.nanidroid.engine.ShioriReply
import com.cattailsw.nanidroid.ghost.BundledGhost
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import com.cattailsw.nanidroid.ghost.loadShellCatalog
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.StageState
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
class ImportOriginIsolationTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun stageCannotAdmitCancelAcknowledgeOrSeeManageSpaceAttempt() = runTest {
        val files = folder.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<String>()
        val runtime = runtime(files, dispatcher, onEvent = { events += it })
        val imports = ImportCoordinator(
            GhostImporter(files, ioDispatcher = dispatcher),
            runtime, backgroundScope
        )
        val consumed = mutableSetOf<String>()
        val attempts = ImportAttemptStore({ it in consumed }, { consumed.add(it) })
        val stage = ImportPickerController(ImportOrigin.STAGE, imports, SavedStateHandle(), attempts, backgroundScope)
        val manage = ImportPickerController(
            ImportOrigin.MANAGE_SPACE, imports, SavedStateHandle(), attempts, backgroundScope
        )
        runtime.start("en")
        stage.restoreAttempt()
        manage.restoreAttempt()
        val id = requireNotNull(manage.beginPicking())
        runCurrent()
        assertEquals(ImportState.Idle, stage.state.value)
        assertTrue(stage.foreignBusy.value)
        assertNull(stage.beginPicking())
        imports.acceptResult(id, ImportOrigin.STAGE) { error("Foreign origin must not open the NAR") }
        assertEquals(ImportState.Picking(id, ImportOrigin.MANAGE_SPACE), imports.state.value)
        manage.acceptPickerResult({ testNar("visitor").inputStream() })
        runCurrent()
        assertTrue(stage.foreignBusy.value)
        stage.cancelRunningOnStop()
        imports.cancelBeforePublication(id, ImportOrigin.STAGE)
        runtime.close()
        runCurrent()
        assertEquals(StageState.Finished, runtime.state.value)
        val result = imports.state.value as ImportState.Completed
        assertEquals(ImportOutcome.Installed("visitor"), result.outcome)
        assertFalse(result.pendingPrompt)
        assertTrue(events.none { it.startsWith("OnInstall") })
        assertTrue(stage.foreignBusy.value)
        imports.acknowledge(id, ImportOrigin.STAGE)
        assertEquals(result, imports.state.value)
        manage.acknowledge(id)
        runCurrent()
        assertEquals(ImportState.Idle, imports.state.value)
        assertFalse(stage.foreignBusy.value)

        val next = requireNotNull(stage.beginPicking())
        stage.acceptPickerResult({ testNar("second").inputStream() })
        runCurrent()
        assertTrue(attempts.wasConsumed(id))
        assertTrue(attempts.wasConsumed(next))
        assertFalse(attempts.consume(id))
    }

    @Test
    fun acknowledgingStageResultDuringRefreshStillOffersSwitch() = runTest {
        val files = folder.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeIo = PausedRead(backgroundScope, dispatcher)
        val runtime = runtime(files, runtimeIo)
        val imports = ImportCoordinator(GhostImporter(files, ioDispatcher = dispatcher), runtime, backgroundScope)
        runtime.start("en")
        runtimeIo.pause()

        val id = requireNotNull(imports.beginPicking())
        imports.acceptResult(id) { testNar("visitor").inputStream() }
        runCurrent()
        assertTrue(runtimeIo.entered.isCompleted)
        val completed = imports.state.value as ImportState.Completed
        assertEquals(ImportOutcome.Installed("visitor"), completed.outcome)
        assertNull(completed.promptResult)
        imports.acknowledge(id)
        assertEquals(ImportState.Idle, imports.state.value)

        runtimeIo.release.complete(Unit)
        runCurrent()
        assertEquals("visitor", (runtime.state.value as StageState.Ready).switchPrompt?.directoryId)
        runtime.dismissSwitch()
        runCurrent()
        assertNull((runtime.state.value as StageState.Ready).switchPrompt)
    }

    @Test
    fun invalidatingAcknowledgedOfferDuringValidationPreventsSwitch() = runTest {
        val files = folder.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeIo = PausedRead(backgroundScope, dispatcher)
        val runtime = runtime(files, runtimeIo)
        val imports = ImportCoordinator(GhostImporter(files, ioDispatcher = dispatcher), runtime, backgroundScope)
        runtime.start("en")
        runtimeIo.pause(afterReads = 1)

        val id = requireNotNull(imports.beginPicking())
        imports.acceptResult(id) { testNar("visitor").inputStream() }
        runCurrent()
        assertTrue(runtimeIo.entered.isCompleted)
        val ready = runtime.state.value as StageState.Ready
        assertEquals(listOf("visitor"), ready.installedGhosts.map { it.directoryId })
        assertNull(ready.switchPrompt)
        imports.acknowledge(id)
        imports.invalidateDeferredPrompt("visitor")

        runtimeIo.release.complete(Unit)
        runCurrent()
        assertNull((runtime.state.value as StageState.Ready).switchPrompt)
    }

    @Test
    fun manageSpacePublicationDuringShellLoadAppearsInFirstReadyChoices() = runTest {
        val files = folder.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val loadingShell = CompletableDeferred<Unit>()
        val releaseShell = CompletableDeferred<Unit>()
        val runtime = runtime(files, dispatcher, shellDirectory = files) {
            loadingShell.complete(Unit)
            releaseShell.await()
        }
        val imports = ImportCoordinator(GhostImporter(files, ioDispatcher = dispatcher), runtime, backgroundScope)
        val startup = launch { runtime.start("en") }
        runCurrent()
        assertTrue(loadingShell.isCompleted)
        assertEquals(StageState.Loading, runtime.state.value)

        val id = requireNotNull(imports.beginPicking(ImportOrigin.MANAGE_SPACE))
        imports.acceptResult(id, ImportOrigin.MANAGE_SPACE) { testNar("visitor").inputStream() }
        runCurrent()
        assertEquals(ImportOutcome.Installed("visitor"), (imports.state.value as ImportState.Completed).outcome)
        assertEquals(StageState.Loading, runtime.state.value)

        releaseShell.complete(Unit)
        startup.join()
        val ready = runtime.state.value as StageState.Ready
        assertEquals(listOf("visitor"), ready.installedGhosts.map { it.directoryId })
        assertNull(ready.switchPrompt)
    }

    private fun TestScope.runtime(
        files: File,
        ioDispatcher: CoroutineDispatcher,
        onEvent: (String) -> Unit = {},
        shellDirectory: File? = null,
        beforeShellLoad: suspend () -> Unit = {}
    ): GhostRuntime = GhostRuntime(
        loadGhost = { BundledGhost("nanidroid", "Nanidroid", "", "", emptyMap(), "", shellDirectory) },
        engineFactory = {
            object : ShioriEngine {
                override suspend fun request(event: ShioriEvent): ShioriReply {
                    onEvent(event.id)
                    return ShioriReply(204)
                }
            }
        },
        bootState = object : BootStateStore {
            override suspend fun recordActivation(directoryId: String) = false

            override suspend fun consumeOnboarding() = false
        },
        scope = backgroundScope,
        installedGhosts = InstalledGhostRepository(files.resolve("ghost")),
        ioDispatcher = ioDispatcher,
        loadCatalog = { directory, numbered, dispatcher ->
            beforeShellLoad()
            loadShellCatalog(directory, numbered, dispatcher)
        },
        elapsedRealtime = { 0L }
    )

    private fun testNar(id: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            mapOf(
                "install.txt" to "type,ghost\ndirectory,$id\n",
                "ghost/master/descript.txt" to "name,$id\nsakura.name,$id\nshiori,satori.dll\n",
                "shell/master/placeholder.txt" to "shell placeholder"
            ).forEach { (name, contents) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private class PausedRead(private val scope: CoroutineScope, private val delegate: CoroutineDispatcher) :
        CoroutineDispatcher() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private var readsBeforePause: Int? = null

        fun pause(afterReads: Int = 0) {
            readsBeforePause = afterReads
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val remaining = readsBeforePause
            if (remaining == 0) {
                readsBeforePause = null
                scope.launch {
                    entered.complete(Unit)
                    release.await()
                    delegate.dispatch(context, block)
                }
            } else {
                readsBeforePause = remaining?.minus(1)
                delegate.dispatch(context, block)
            }
        }
    }
}
