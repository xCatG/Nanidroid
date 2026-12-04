package com.cattailsw.nanidroid.space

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
import com.cattailsw.nanidroid.install.GhostImporter
import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.install.ImportOrigin
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Str
import com.cattailsw.nanidroid.introspection.ReflexTestDriver
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.NativePort
import com.cattailsw.nanidroid.runtime.StageState
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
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
class ManageSpaceReflexTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun idleRemovalProtectsBundledAndRejectsStaleAndUnfocusedActions() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.disk.root.resolve("broken").mkdir()
        val (store, driver) = fixture.store(this)
        driver.settle { !it.isLoading && it.selectedGhostId == "visitor" }
        val oldRoot = store.introspection()
        assertFalse(oldRoot.dispatch("request_remove", mapOf("directoryId" to Str("nanidroid"))))
        assertTrue(driver.requestRemove("broken"))
        val modal = driver.focused()
        assertEquals("confirm_remove_ghost", modal.name)
        assertFalse(store.introspection().dispatch("start_import"))
        assertFalse(oldRoot.dispatch("refresh"))
        assertTrue(driver.dispatch("cancel_remove"))
        assertFalse(modal.dispatch("confirm_remove"))
        assertTrue(fixture.disk.root.resolve("broken").exists())
        fixture.removeWithReflex(driver, "broken")
        fixture.removeWithReflex(driver, "visitor")
        assertEquals("nanidroid", fixture.disk.last.read())
        assertEquals(StageState.Loading, fixture.runtime.state.value)
        assertTrue(fixture.native.loaded.isEmpty())
    }

    @Test
    fun selectedActiveRemovalReimportAndSwitchAllGoThroughTheStore() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        fixture.runtime.setResumed(true)
        val bundle = fixture.disk.files.resolve("source.nar").apply { writeBytes(testNar("visitor")) }
        val (_, driver) = fixture.store(this) {
            val id = requireNotNull(fixture.imports.beginPicking(ImportOrigin.MANAGE_SPACE))
            fixture.imports.acceptResult(id, ImportOrigin.MANAGE_SPACE) { bundle.inputStream() }
        }
        driver.settle { !it.isLoading }
        val visitor = fixture.disk.root.resolve("visitor")
        visitor.resolve("saved.dat").writeText("previous installation")
        fixture.removeWithReflex(driver, "visitor")
        assertFalse(visitor.exists())
        assertFalse(fixture.native.shutdowns.single())
        assertEquals("nanidroid", fixture.runtime.selectedGhostId.value)

        assertTrue(driver.dispatch("start_import"))
        driver.settle { !it.isLoading && it.message == SpaceMessage.ImportInstalled("visitor") }
        assertTrue(bundle.isFile)
        assertTrue(visitor.isDirectory)
        assertFalse(visitor.resolve("saved.dat").exists())
        assertNull((fixture.runtime.state.value as StageState.Ready).switchPrompt)
        assertTrue(fixture.native.events.none { it.startsWith("OnInstall") })
        fixture.switchTo("visitor", this)
        assertEquals("visitor", fixture.runtime.selectedGhostId.value)
        assertEquals(2, fixture.native.events.count { it == "OnFirstBoot" })
    }

    @Test
    fun loadingRemovalWaitsForCandidateAndThenReleasesIt() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        val gate = CompletableDeferred<Unit>()
        fixture.native.loadGate = gate
        val boot = async { fixture.runtime.start("en") }
        runCurrent()
        assertEquals(listOf("visitor"), fixture.native.loaded)
        val removal = async { fixture.remove("visitor") }
        runCurrent()
        assertFalse(removal.isCompleted)
        assertTrue(fixture.disk.root.resolve("visitor").exists())
        gate.complete(Unit)
        boot.await()
        assertEquals(RemovalOutcome.Removed, removal.await())
        assertEquals(listOf(false), fixture.native.shutdowns)
        assertEquals("nanidroid", fixture.runtime.selectedGhostId.value)
    }

    @Test
    fun switchDialogueTargetRemovalPreservesFromAndSourceRemovalUsesBundledFallback() = runTest {
        for (remove in listOf("visitor", "second")) {
            val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
            fixture.runtime.start("en")
            fixture.native.changingReply = farewell
            fixture.switchTo("second", this)
            assertEquals("visitor", fixture.runtime.selectedGhostId.value)
            assertEquals(RemovalOutcome.Removed, fixture.remove(remove))
            if (remove == "second") {
                assertTrue(fixture.native.shutdowns.isEmpty())
                assertEquals("visitor", fixture.runtime.selectedGhostId.value)
            } else {
                assertEquals(listOf(false), fixture.native.shutdowns)
                assertEquals("nanidroid", fixture.runtime.selectedGhostId.value)
            }
            assertNull((fixture.runtime.state.value as StageState.Ready).switchPrompt)
        }
    }

    @Test
    fun switchUnloadJoinsOutgoingSaveAndDivertsOnlyAReservedIncomingTarget() = runTest {
        for (remove in listOf("visitor", "second")) {
            val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
            fixture.runtime.start("en")
            val gate = CompletableDeferred<Unit>()
            fixture.native.shutdownGate = gate
            fixture.switchTo("second", this)
            assertEquals(listOf(true), fixture.native.shutdowns)
            val removal = async { fixture.remove(remove) }
            runCurrent()
            assertFalse(removal.isCompleted)
            gate.complete(Unit)
            assertEquals(RemovalOutcome.Removed, removal.await())
            assertEquals(listOf(true), fixture.native.shutdowns)
            assertEquals(if (remove == "second") "nanidroid" else "second", fixture.runtime.selectedGhostId.value)
        }
    }

    @Test
    fun switchLoadingRemovalWaitsAndThenReleasesIncomingCandidate() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        val gate = CompletableDeferred<Unit>()
        fixture.native.loadGate = gate
        fixture.switchTo("second", this)
        assertEquals(listOf("visitor", "second"), fixture.native.loaded)
        val removal = async { fixture.remove("second") }
        runCurrent()
        assertFalse(removal.isCompleted)
        gate.complete(Unit)
        assertEquals(RemovalOutcome.Removed, removal.await())
        assertEquals(listOf(true, false), fixture.native.shutdowns)
        assertEquals("nanidroid", fixture.runtime.selectedGhostId.value)
    }

    @Test
    fun pausedCloseFastFinishesAndFinishedRemovalLeavesEngineCold() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        fixture.native.closeReply = farewell
        fixture.runtime.close()
        runCurrent()
        assertTrue(fixture.native.shutdowns.isEmpty())
        assertEquals(RemovalOutcome.Removed, fixture.remove("visitor"))
        assertEquals(StageState.Finished, fixture.runtime.state.value)
        assertEquals(listOf(false), fixture.native.shutdowns)
        assertEquals(RemovalOutcome.Removed, fixture.remove("second"))
        assertEquals(StageState.Finished, fixture.runtime.state.value)
        assertEquals(listOf("visitor"), fixture.native.loaded)
    }

    @Test
    fun closingSwitchJoinsOneReleaseAndStaysFinished() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        val gate = CompletableDeferred<Unit>()
        fixture.native.shutdownGate = gate
        fixture.switchTo("second", this)
        fixture.runtime.close()
        runCurrent()
        val removal = async { fixture.remove("visitor") }
        runCurrent()
        assertFalse(removal.isCompleted)
        gate.complete(Unit)
        assertEquals(RemovalOutcome.Removed, removal.await())
        assertEquals(StageState.Finished, fixture.runtime.state.value)
        assertEquals(listOf(true), fixture.native.shutdowns)
        assertEquals(listOf("visitor"), fixture.native.loaded)
    }

    @Test
    fun nativeQuarantineAfterLiveRecoveryBlocksOnlyTheUnreleasedDirectory() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        fixture.runtime.setResumed(true)
        runCurrent()
        fixture.native.quarantineOnClick = true
        fixture.runtime.click(0, 0, 0)
        runCurrent()
        assertEquals("nanidroid", fixture.runtime.selectedGhostId.value)
        assertEquals(RemovalOutcome.BlockedQuarantined, fixture.remove("visitor"))
        assertTrue(fixture.disk.root.resolve("visitor").exists())
        assertEquals(RemovalOutcome.Removed, fixture.remove("second"))
    }

    private class RuntimeFixture(files: File, scope: TestScope, saved: String) {
        val disk = StorageFixture(files, scope)
        val native = TestNativePort()
        val runtime: GhostRuntime
        val imports: ImportCoordinator
        private val coordinator: GhostSpaceCoordinator

        init {
            disk.install("nanidroid")
            disk.install("visitor", native = true)
            disk.install("second", native = true)
            disk.last.write(saved)
            runtime = GhostRuntime(
                loadGhost = { BundledGhost("nanidroid", "Nanidroid", "", "", emptyMap(), "") },
                engineFactory = {
                    object : ShioriEngine {
                        override suspend fun request(event: ShioriEvent) = ShioriReply(204)
                    }
                },
                bootState = disk.boot,
                scope = scope.backgroundScope,
                installedGhosts = disk.repository,
                lastGhostStore = disk.last,
                nativeHost = native,
                ioDispatcher = disk.dispatcher,
                elapsedRealtime = { scope.testScheduler.currentTime }
            )
            val importer = GhostImporter(
                files, namespace = disk.namespace, ioDispatcher = disk.dispatcher
            )
            imports = ImportCoordinator(importer, runtime, scope.backgroundScope)
            coordinator = GhostSpaceCoordinator(disk.storage, runtime, imports)
        }

        fun store(scope: TestScope, picker: ImportPickerPort = ImportPickerPort {}) =
            ManageSpaceStore(coordinator, imports, scope.backgroundScope, picker).let { store ->
                store to ReflexTestDriver(scope, store.state, store::introspection)
            }

        suspend fun remove(id: String): RemovalOutcome {
            val row = disk.storage.scan().ghosts.single { it.directoryId == id }
            return coordinator.removeGhost(id, row.incarnation)
        }

        suspend fun removeWithReflex(driver: ReflexTestDriver<ManageSpaceState>, id: String) {
            assertTrue(driver.requestRemove(id))
            assertTrue(driver.dispatch("confirm_remove"))
            driver.settle { !it.isLoading && it.message == SpaceMessage.Removed(id) }
            assertFalse(disk.root.resolve(id).exists())
        }

        fun switchTo(id: String, scope: TestScope) {
            runtime.selectGhost(id)
            scope.runCurrent()
            check((runtime.state.value as StageState.Ready).switchPrompt?.directoryId == id)
            runtime.confirmSwitch()
            scope.runCurrent()
        }
    }

    private class TestNativePort : NativePort {
        override val availability = MutableStateFlow(NativeAvailability.Available)
        var loadGate: CompletableDeferred<Unit>? = null
        var shutdownGate: CompletableDeferred<Unit>? = null
        var changingReply = ShioriReply(204)
        var closeReply = ShioriReply(204)
        var quarantineOnClick = false
        val loaded = mutableListOf<String>()
        val shutdowns = mutableListOf<Boolean>()
        val events = mutableListOf<String>()

        override suspend fun load(kind: NativeKind, directory: File, libraryName: String): NativeLoadResult {
            loaded += requireNotNull(directory.parentFile?.parentFile).name
            loadGate?.await()
            availability.value = NativeAvailability.Occupied
            return NativeLoadResult.Loaded(NativeLease(loaded.size.toLong()))
        }

        override suspend fun request(lease: NativeLease, event: ShioriEvent): ShioriReply {
            events += event.id
            return when (event.id) {
                "OnGhostChanging" -> changingReply
                "OnClose" -> closeReply
                "OnMouseClick" -> {
                    if (quarantineOnClick) {
                        availability.value = NativeAvailability.Quarantined
                        error("Native request failed")
                    }
                    ShioriReply(204)
                }
                else -> ShioriReply(204)
            }
        }

        override suspend fun unload(lease: NativeLease): NativeUnloadResult = error("Use shutdown")

        override suspend fun shutdown(
            lease: NativeLease,
            notifyDestroy: Boolean,
            timeoutMillis: Long
        ): NativeShutdownResult {
            shutdowns += notifyDestroy
            shutdownGate?.await()
            availability.value = NativeAvailability.Available
            return NativeShutdownResult.Completed
        }
    }

    private companion object {
        val farewell = ShioriReply(200, "\\q[Leave,chosen]\\e")
    }
}

private fun ReflexTestDriver<ManageSpaceState>.requestRemove(id: String) =
    dispatch("request_remove", mapOf("directoryId" to Str(id)))

internal fun testNar(id: String): ByteArray {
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
