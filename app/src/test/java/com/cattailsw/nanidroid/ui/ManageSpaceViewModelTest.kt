package com.cattailsw.nanidroid.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import com.cattailsw.nanidroid.install.GhostImporter
import com.cattailsw.nanidroid.install.ImportAttemptStore
import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.install.ImportOrigin
import com.cattailsw.nanidroid.install.ImportState
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.space.ClearAllDataPort
import com.cattailsw.nanidroid.space.GhostSpaceCoordinator
import com.cattailsw.nanidroid.space.SpaceMessage
import com.cattailsw.nanidroid.space.StorageFixture
import com.cattailsw.nanidroid.space.testNar
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ManageSpaceViewModelTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun ownerClearAbandonsPendingPickAfterOrdinaryStopAndHostRecreation() = testViewModels { fixture ->
        val owner = fixture.newModel()
        val originalHost = Any()
        owner.onImportActivityStart(originalHost)
        runCurrent()
        val id = requireNotNull(owner.beginPicking())
        val picking = ImportState.Picking(id, ImportOrigin.MANAGE_SPACE)
        owner.setImportActivityStarted(originalHost, false)
        owner.cancelRunningOnStop()
        assertEquals(picking, fixture.imports.state.value)

        val observerSaved = SavedStateHandle()
        val observer = fixture.newModel(observerSaved)
        observer.onImportActivityStart(Any())
        owner.onImportActivityStart(Any())
        runCurrent()
        fixture.clear(observer)
        assertEquals(picking, fixture.imports.state.value)

        fixture.clear(owner)
        assertEquals(ImportState.Idle, fixture.imports.state.value)
        assertNull(observerSaved.get<String>("import_attempt_id"))
        val replacement = fixture.newModel()
        replacement.onImportActivityStart(Any())
        runCurrent()
        assertNotNull(replacement.beginPicking())
    }

    @Test fun stoppingSecondWindowLeavesOwnersRunningImportIntact() = testViewModels { fixture ->
        val owner = fixture.newModel()
        val observer = fixture.newModel()
        val observerHost = Any()
        owner.onImportActivityStart(Any())
        observer.onImportActivityStart(observerHost)
        runCurrent()
        val id = requireNotNull(owner.beginPicking())
        owner.submitPickerResult { testNar("visitor").inputStream() }
        runCurrent()
        val running = ImportState.Running(id, ImportOrigin.MANAGE_SPACE)
        assertEquals(running, fixture.imports.state.value)

        observer.setImportActivityStarted(observerHost, false)
        observer.cancelRunningOnStop()
        runCurrent()
        assertEquals(running, fixture.imports.state.value)
        fixture.releaseImport.complete(Unit)
        runCurrent()
        assertTrue(fixture.disk.root.resolve("visitor").isDirectory)
    }

    @Test fun restoredPickerCanCancelItsRunningImportOnStop() = testViewModels { fixture ->
        val saved = SavedStateHandle(mapOf("import_attempt_id" to "restored", "import_phase" to "picking"))
        val owner = fixture.newModel(saved)
        val host = Any()
        owner.onImportActivityStart(host)
        runCurrent()
        assertEquals(ImportState.Picking("restored", ImportOrigin.MANAGE_SPACE), fixture.imports.state.value)
        owner.submitPickerResult { testNar("visitor").inputStream() }
        runCurrent()
        assertEquals(ImportState.Running("restored", ImportOrigin.MANAGE_SPACE), fixture.imports.state.value)

        owner.setImportActivityStarted(host, false)
        owner.cancelRunningOnStop()
        runCurrent()
        assertEquals(SpaceMessage.ImportCancelled, owner.state.value.message)
        assertEquals(ImportState.Idle, fixture.imports.state.value)
    }

    @Test fun cancelRunningOnStopFollowedByOwnerClearSettlesToIdleAndUnblocksStage() = testViewModels { fixture ->
        val owner = fixture.newModel()
        val host = Any()
        owner.onImportActivityStart(host)
        runCurrent()
        val id = requireNotNull(owner.beginPicking())
        owner.submitPickerResult { testNar("visitor").inputStream() }
        runCurrent()
        assertEquals(ImportState.Running(id, ImportOrigin.MANAGE_SPACE), fixture.imports.state.value)

        owner.setImportActivityStarted(host, false)
        owner.cancelRunningOnStop()
        fixture.clear(owner)
        assertEquals(ImportState.Running(id, ImportOrigin.MANAGE_SPACE), fixture.imports.state.value)
        assertNull(fixture.imports.beginPicking(ImportOrigin.STAGE))

        fixture.releaseImport.complete(Unit)
        runCurrent()
        assertEquals(ImportState.Idle, fixture.imports.state.value)
        assertFalse(fixture.disk.root.resolve("visitor").exists())
        assertNotNull(fixture.imports.beginPicking(ImportOrigin.STAGE))
    }

    @Test fun ownerClearDuringRunningAfterMoveCommitsKeepsGhostAndRefreshesListeners() = testViewModels { fixture ->
        fixture.disk.install("nanidroid")
        fixture.runtime.start("en")
        runCurrent()
        val owner = fixture.newModel()
        val observer = fixture.newModel()
        owner.onImportActivityStart(Any())
        observer.onImportActivityStart(Any())
        runCurrent()
        assertFalse(observer.state.value.isLoading)

        owner.beginPicking()
        fixture.afterMove = { fixture.clear(owner) }
        owner.submitPickerResult { testNar("visitor").inputStream() }
        fixture.releaseImport.complete(Unit)
        runCurrent()

        assertEquals(ImportState.Idle, fixture.imports.state.value)
        assertTrue(fixture.disk.root.resolve("visitor").isDirectory)
        assertEquals(1L, fixture.imports.installationVersion.value)
        val ready = fixture.runtime.state.value as StageState.Ready
        assertTrue(ready.installedGhosts.any { it.directoryId == "visitor" })
        assertTrue(observer.state.value.ghosts.any { it.directoryId == "visitor" })
        assertNull(observer.state.value.message)
    }

    @Test fun clearingObserverWhileOwnerRunningDoesNotDiscardOwnersAttempt() = testViewModels { fixture ->
        val owner = fixture.newModel()
        val observer = fixture.newModel()
        owner.onImportActivityStart(Any())
        observer.onImportActivityStart(Any())
        runCurrent()

        val id = requireNotNull(owner.beginPicking())
        owner.submitPickerResult { testNar("visitor").inputStream() }
        runCurrent()
        val running = ImportState.Running(id, ImportOrigin.MANAGE_SPACE)
        assertEquals(running, fixture.imports.state.value)

        fixture.clear(observer)
        assertEquals(running, fixture.imports.state.value)
        fixture.releaseImport.complete(Unit)
        runCurrent()
        assertEquals(SpaceMessage.ImportInstalled("visitor"), owner.state.value.message)
        assertEquals(ImportState.Idle, fixture.imports.state.value)
        assertTrue(fixture.disk.root.resolve("visitor").isDirectory)
    }

    @Test fun discardedImportReleasesCoordinatorEvenWhenRuntimeRefreshIsCancelled() = testViewModels { fixture ->
        fixture.disk.install("nanidroid")
        fixture.runtime.start("en")
        runCurrent()
        val owner = fixture.newModel()
        owner.onImportActivityStart(Any())
        runCurrent()

        owner.beginPicking()
        fixture.afterMove = {
            fixture.clear(owner)
            fixture.cancelRuntimeOnNextIo = true
        }
        owner.submitPickerResult { testNar("visitor").inputStream() }
        fixture.releaseImport.complete(Unit)
        runCurrent()

        assertEquals(ImportState.Idle, fixture.imports.state.value)
        assertTrue(fixture.disk.root.resolve("visitor").isDirectory)
        assertNotNull(fixture.imports.beginPicking(ImportOrigin.STAGE))
    }

    @Test fun freshViewModelWithMatchingSavedIdObservesAlreadyCompletedAttemptBeforeOnStart() =
        testViewModels { fixture ->
            val id = requireNotNull(fixture.imports.beginPicking(ImportOrigin.MANAGE_SPACE))
            fixture.imports.acceptResult(id, ImportOrigin.MANAGE_SPACE) { testNar("visitor").inputStream() }
            fixture.releaseImport.complete(Unit)
            runCurrent()
            assertEquals(ImportState.Completed::class, fixture.imports.state.value::class)

            val saved = SavedStateHandle(mapOf("import_attempt_id" to id, "import_phase" to "running"))
            val recreated = fixture.newModel(saved)
            runCurrent()

            assertEquals(SpaceMessage.ImportInstalled("visitor"), recreated.state.value.message)
            assertEquals(ImportState.Idle, fixture.imports.state.value)

            recreated.onImportActivityStart(Any())
            runCurrent()
            assertFalse(recreated.importInterrupted.value)
        }

    private fun testViewModels(block: suspend TestScope.(Fixture) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fixture = Fixture(folder.newFolder(), this)
        try {
            block(fixture)
        } finally {
            fixture.releaseImport.complete(Unit)
            fixture.clearAll()
            Dispatchers.resetMain()
        }
    }

    private class Fixture(files: File, scope: TestScope) {
        val disk = StorageFixture(files, scope)
        val releaseImport = CompletableDeferred<Unit>()
        var afterMove: () -> Unit = {}
        var cancelRuntimeOnNextIo = false
        private val applicationScope = scope.backgroundScope
        private val runtimeScope =
            CoroutineScope(SupervisorJob(applicationScope.coroutineContext.job) + disk.dispatcher)
        private val runtimeIoDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (cancelRuntimeOnNextIo) {
                    cancelRuntimeOnNextIo = false
                    runtimeScope.cancel()
                }
                disk.dispatcher.dispatch(context, block)
            }
        }
        val runtime = GhostRuntime(
            loadGhost = {
                com.cattailsw.nanidroid.ghost.BundledGhost("nanidroid", "Nanidroid", "", "", emptyMap(), "")
            },
            engineFactory = {
                object : com.cattailsw.nanidroid.engine.ShioriEngine {
                    override suspend fun request(event: com.cattailsw.nanidroid.engine.ShioriEvent) =
                        com.cattailsw.nanidroid.engine.ShioriReply(204)
                }
            },
            bootState = disk.boot,
            scope = runtimeScope,
            installedGhosts = disk.repository,
            lastGhostStore = disk.last,
            ioDispatcher = runtimeIoDispatcher,
            elapsedRealtime = { 0L }
        )
        private val importer = GhostImporter(
            files,
            namespace = disk.namespace,
            awaitRecovery = { releaseImport.await() },
            afterMove = { afterMove() },
            ioDispatcher = disk.dispatcher
        )
        val imports = ImportCoordinator(importer, runtime, applicationScope)
        private val coordinator = GhostSpaceCoordinator(disk.storage, runtime, imports)
        private val consumed = mutableSetOf<String>()
        private val attempts = ImportAttemptStore({ it in consumed }, { consumed.add(it) })
        private val stores = mutableMapOf<ManageSpaceViewModel, ViewModelStore>()

        fun newModel(saved: SavedStateHandle = SavedStateHandle()): ManageSpaceViewModel {
            val store = ViewModelStore()
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T =
                    ManageSpaceViewModel(
                        coordinator, imports, applicationScope, ClearAllDataPort { error("Unexpected reset") },
                        saved, attempts
                    ) as T
            }
            val model = ViewModelProvider.create(store, factory)[ManageSpaceViewModel::class]
            stores[model] = store
            return model
        }

        fun clear(model: ManageSpaceViewModel) {
            requireNotNull(stores.remove(model)).clear()
        }

        fun clearAll() = stores.values.forEach { it.clear() }
    }
}
