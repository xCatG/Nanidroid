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
import com.cattailsw.nanidroid.space.ClearAllDataPort
import com.cattailsw.nanidroid.space.GhostSpaceCoordinator
import com.cattailsw.nanidroid.space.SpaceMessage
import com.cattailsw.nanidroid.space.StorageFixture
import com.cattailsw.nanidroid.space.testNar
import java.io.File
import kotlin.reflect.KClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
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
        private val applicationScope = scope.backgroundScope
        private val runtime = GhostRuntime(
            loadGhost = { error("The stage remains cold") },
            engineFactory = { error("The stage remains cold") },
            bootState = disk.boot,
            scope = applicationScope,
            installedGhosts = disk.repository,
            lastGhostStore = disk.last,
            ioDispatcher = disk.dispatcher
        )
        private val importer = GhostImporter(
            files, namespace = disk.namespace, awaitRecovery = { releaseImport.await() }, ioDispatcher = disk.dispatcher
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
