package com.cattailsw.nanidroid.install

import androidx.lifecycle.SavedStateHandle
import com.cattailsw.nanidroid.engine.ShioriEngine
import com.cattailsw.nanidroid.engine.ShioriEvent
import com.cattailsw.nanidroid.engine.ShioriReply
import com.cattailsw.nanidroid.ghost.BundledGhost
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.space.StorageFixture
import com.cattailsw.nanidroid.space.testNar
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
        val disk = StorageFixture(folder.newFolder(), this)
        val events = mutableListOf<String>()
        val runtime = GhostRuntime(
            loadGhost = { BundledGhost("nanidroid", "Nanidroid", "", "", emptyMap(), "") },
            engineFactory = {
                object : ShioriEngine {
                    override suspend fun request(event: ShioriEvent): ShioriReply {
                        events += event.id
                        return ShioriReply(204)
                    }
                }
            },
            bootState = disk.boot,
            scope = backgroundScope,
            installedGhosts = disk.repository,
            ioDispatcher = disk.dispatcher,
            elapsedRealtime = { 0L }
        )
        val imports = ImportCoordinator(
            GhostImporter(disk.files, namespace = disk.namespace, ioDispatcher = disk.dispatcher),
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
        assertTrue(stage.foreignBusy)
        assertNull(stage.beginPicking())
        imports.acceptResult(id, ImportOrigin.STAGE) { error("Foreign origin must not open the NAR") }
        assertEquals(ImportState.Picking(id, ImportOrigin.MANAGE_SPACE), imports.state.value)
        manage.acceptPickerResult({ testNar("visitor").inputStream() })
        stage.cancelRunningOnStop()
        imports.cancelBeforePublication(id, ImportOrigin.STAGE)
        runtime.close()
        runCurrent()
        assertEquals(StageState.Finished, runtime.state.value)
        val result = imports.state.value as ImportState.Completed
        assertEquals(ImportOutcome.Installed("visitor"), result.outcome)
        assertFalse(result.pendingPrompt)
        assertTrue(events.none { it.startsWith("OnInstall") })
        imports.acknowledge(id, ImportOrigin.STAGE)
        assertEquals(result, imports.state.value)
        manage.acknowledge(id)
        assertEquals(ImportState.Idle, imports.state.value)

        val next = requireNotNull(stage.beginPicking())
        stage.acceptPickerResult({ testNar("second").inputStream() })
        runCurrent()
        assertTrue(attempts.wasConsumed(id))
        assertTrue(attempts.wasConsumed(next))
        assertFalse(attempts.consume(id))
    }
}
