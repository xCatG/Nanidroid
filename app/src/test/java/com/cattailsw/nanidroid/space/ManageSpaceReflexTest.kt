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
import com.cattailsw.nanidroid.install.ImportState
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Bool
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Str
import com.cattailsw.nanidroid.introspection.ReflexTestDriver
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.NativePort
import com.cattailsw.nanidroid.runtime.StageState
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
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
class ManageSpaceReflexTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun secondStoreReflectsInFlightRemovalAndBlocksMutationsUntilItFinishes() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        val (_, first) = fixture.store(this)
        first.settle { !it.isLoading }
        val shutdownGate = CompletableDeferred<Unit>()
        fixture.native.shutdownGate = shutdownGate
        try {
            assertTrue(first.requestRemove("visitor"))
            assertTrue(first.dispatch("confirm_remove"))

            val (secondStore, second) = fixture.store(this)
            assertEquals(SpaceOperation.Removing("visitor"), secondStore.state.value.operation)
            val duringRemoval = second.settle { !it.isLoading }
            assertEquals(SpaceOperation.Removing("visitor"), duringRemoval.operation)
            assertTrue(second.focused().actions.isEmpty())
            assertFalse(secondStore.dispatch(ManageSpaceAction.RequestClearAllData))
            assertFalse(secondStore.dispatch(ManageSpaceAction.RequestRemove("second")))
            assertFalse(secondStore.dispatch(ManageSpaceAction.StartImport))

            shutdownGate.complete(Unit)
            first.settle { !it.isLoading && it.message == SpaceMessage.Removed("visitor") }
            assertEquals("nanidroid", fixture.disk.last.read())
            second.settle { !it.isLoading && it.ghosts.none { ghost -> ghost.directoryId == "visitor" } }
            assertTrue(second.dispatch("clear_all_data"))
            assertTrue(second.dispatch("cancel_clear_all_data"))
            fixture.runtime.close()
            runCurrent()
            assertEquals("nanidroid", secondStore.state.value.selectedGhostId)
        } finally {
            shutdownGate.complete(Unit)
        }
    }

    @Test
    fun failedRemovalOfActiveGhostLeavesItsSavedSelectionIntact() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        fixture.disk.files.resolve("delete-staging").writeText("Staging path is a file")
        val (store, driver) = fixture.store(this)
        driver.settle { !it.isLoading && it.selectedGhostId == "visitor" }

        assertTrue(driver.requestRemove("visitor"))
        assertTrue(driver.dispatch("confirm_remove"))
        driver.settle { !it.isLoading && it.message == SpaceMessage.RemovalFailed }
        assertTrue(fixture.disk.root.resolve("visitor").isDirectory)
        assertEquals("visitor", fixture.disk.last.read())
        assertEquals("nanidroid", store.state.value.selectedGhostId)

        fixture.runtime.close()
        runCurrent()
        assertEquals(StageState.Finished, fixture.runtime.state.value)
        assertEquals("visitor", store.state.value.selectedGhostId)
        assertTrue(driver.requestRemove("visitor"))
        assertEquals(Bool(true), driver.focused().state.values["selected"])
    }

    @Test
    fun removalFallbackPreservesAnIndependentSavedSelection() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        fixture.runtime.start("en")
        val shutdownGate = CompletableDeferred<Unit>()
        fixture.native.shutdownGate = shutdownGate
        val removal = async { fixture.remove("visitor") }
        try {
            runCurrent()
            assertEquals(listOf(false), fixture.native.shutdowns)
            assertFalse(removal.isCompleted)
            fixture.disk.last.write("second")
        } finally {
            shutdownGate.complete(Unit)
        }
        assertEquals(RemovalOutcome.Removed, removal.await())
        assertEquals("second", fixture.disk.last.read())
        fixture.runtime.close()
        runCurrent()
        assertEquals("second", fixture.runtime.selectedGhostId.value)
    }

    @Test
    fun stageResultBlocksOnlyPickerAdmissionUntilAcknowledged() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        var pickerCalls = 0
        val (store, driver) = fixture.store(this) {
            pickerCalls++
            requireNotNull(fixture.imports.beginPicking(ImportOrigin.MANAGE_SPACE))
        }
        driver.settle { !it.isLoading }
        val idleRoot = driver.focused()
        val stageAttempt = requireNotNull(fixture.imports.beginPicking(ImportOrigin.STAGE))
        fixture.imports.acceptResult(stageAttempt) { byteArrayOf(1).inputStream() }
        runCurrent()
        assertEquals(ImportOrigin.STAGE, (fixture.imports.state.value as ImportState.Completed).origin)
        assertEquals(SpaceOperation.Idle, store.state.value.operation)
        assertFalse(idleRoot.dispatch("start_import"))
        assertFalse(driver.focused().actions.any { it.name == "start_import" })
        assertFalse(store.dispatch(ManageSpaceAction.StartImport))
        assertEquals(0, pickerCalls)
        assertTrue(driver.dispatch("refresh"))
        assertTrue(driver.requestRemove("visitor"))
        assertTrue(driver.dispatch("cancel_remove"))
        assertTrue(driver.dispatch("clear_all_data"))
        assertTrue(driver.dispatch("cancel_clear_all_data"))

        fixture.imports.acknowledge(stageAttempt)
        assertTrue(driver.dispatch("start_import"))
        assertEquals(1, pickerCalls)
        assertEquals(ImportOrigin.MANAGE_SPACE, (fixture.imports.state.value as ImportState.Picking).origin)
    }

    @Test
    fun clearAllDataOwnsModalFocusAndConsumesConfirmationBeforeInvokingThePort() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        var resets = 0
        lateinit var store: ManageSpaceStore
        val port = ClearAllDataPort {
            assertFalse(store.state.value.confirmingClearAllData)
            assertFalse(store.dispatch(ManageSpaceAction.ConfirmClearAllData))
            resets++
            true
        }
        val (createdStore, driver) = fixture.store(this, clearAllData = port)
        store = createdStore
        assertFalse(store.dispatch(ManageSpaceAction.RequestClearAllData))
        driver.settle { !it.isLoading }
        val root = store.introspection()
        assertTrue(driver.requestRemove("visitor"))
        assertFalse(store.dispatch(ManageSpaceAction.RequestClearAllData))
        assertTrue(driver.dispatch("cancel_remove"))

        assertTrue(driver.dispatch("clear_all_data"))
        val cancelled = driver.focused()
        assertEquals("confirm_clear_all_data", cancelled.name)
        assertEquals(listOf("confirm_clear_all_data", "cancel_clear_all_data"), cancelled.actions.map { it.name })
        assertTrue(store.introspection().actions.isEmpty())
        assertFalse(root.dispatch("refresh"))
        assertFalse(store.introspection().dispatch("refresh"))
        assertFalse(store.dispatch(ManageSpaceAction.StartImport))
        assertFalse(cancelled.dispatch("confirm_clear_all_data", mapOf("unexpected" to Str("parameter"))))
        assertTrue(driver.dispatch("cancel_clear_all_data"))
        assertEquals(0, resets)
        assertFalse(cancelled.dispatch("confirm_clear_all_data"))

        assertTrue(driver.dispatch("clear_all_data"))
        val confirmed = driver.focused()
        assertTrue(confirmed.dispatch("confirm_clear_all_data"))
        assertFalse(confirmed.dispatch("confirm_clear_all_data"))
        assertFalse(store.dispatch(ManageSpaceAction.ConfirmClearAllData))
        assertEquals("manage_space", driver.focused().name)
        assertEquals(1, resets)
    }

    @Test
    fun clearAllDataCannotStartWhileImportingOrRemoving() = runTest {
        val importGate = CompletableDeferred<Unit>()
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor", beforeImport = { importGate.await() })
        fixture.runtime.start("en")
        val (store, driver) = fixture.store(this)
        driver.settle { !it.isLoading }
        assertTrue(driver.dispatch("clear_all_data"))
        val idleModal = driver.focused()

        val id = requireNotNull(fixture.imports.beginPicking(ImportOrigin.MANAGE_SPACE))
        fixture.imports.acceptResult(id, ImportOrigin.MANAGE_SPACE) { testNar("incoming").inputStream() }
        // Direct dispatch also checks coordinator state before the asynchronous observer catches up.
        assertFalse(idleModal.dispatch("confirm_clear_all_data"))
        assertFalse(store.dispatch(ManageSpaceAction.ConfirmClearAllData))
        driver.settle { it.operation == SpaceOperation.Importing }
        assertFalse(driver.dispatch("clear_all_data"))
        assertFalse(driver.dispatch("confirm_clear_all_data"))
        assertEquals(listOf("cancel_clear_all_data"), driver.focused().actions.map { it.name })
        importGate.complete(Unit)
        driver.settle { !it.isLoading && it.message == SpaceMessage.ImportInstalled("incoming") }
        assertTrue(driver.dispatch("cancel_clear_all_data"))

        val removalGate = CompletableDeferred<Unit>()
        fixture.native.shutdownGate = removalGate
        assertTrue(driver.requestRemove("visitor"))
        assertTrue(driver.dispatch("confirm_remove"))
        driver.settle { it.operation == SpaceOperation.Removing("visitor") }
        assertFalse(store.dispatch(ManageSpaceAction.RequestClearAllData))
        assertFalse(driver.dispatch("clear_all_data"))
        removalGate.complete(Unit)
        driver.settle { !it.isLoading && it.message == SpaceMessage.Removed("visitor") }
        assertTrue(driver.dispatch("clear_all_data"))
        assertTrue(driver.dispatch("cancel_clear_all_data"))
    }

    @Test
    fun clearAllDataFailureIsVisibleWhenThePortRejectsOrThrows() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        var calls = 0
        val port = ClearAllDataPort {
            if (++calls == 2) error("Platform error")
            false
        }
        val (_, driver) = fixture.store(this, clearAllData = port)
        driver.settle { !it.isLoading }
        repeat(2) {
            assertTrue(driver.dispatch("clear_all_data"))
            assertTrue(driver.dispatch("confirm_clear_all_data"))
            val state = driver.settle { it.message == SpaceMessage.ClearAllDataFailed }
            assertFalse(state.confirmingClearAllData)
            assertTrue(driver.focused().state.toJson().contains("\"code\":\"clear_all_data_failed\""))
            assertTrue(driver.dispatch("dismiss_message"))
        }
        assertEquals(2, calls)
    }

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
            assertEquals(if (remove == "second") "visitor" else "second", fixture.disk.last.read())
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

    @Test
    fun multipleLiveStoresConvergeOnLatestGhostListAndOnlyOwnerAcknowledges() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        var ownedId: String? = null
        val (ownerStore, ownerDriver) = fixture.store(this, ownsAttempt = { it == ownedId })
        val gateableDispatcher = GateableDispatcher(StandardTestDispatcher(testScheduler))
        val observerScope = CoroutineScope(SupervisorJob() + gateableDispatcher)
        val observerStore = ManageSpaceStore(
            fixture.coordinator,
            fixture.imports,
            backgroundScope,
            ImportPickerPort {},
            ClearAllDataPort { error("Unexpected reset") },
            observationScope = observerScope,
            ownsAttempt = { false }
        )
        val observerDriver = ReflexTestDriver(this, observerStore.state, observerStore::introspection)
        ownerDriver.settle { !it.isLoading }
        observerDriver.settle { !it.isLoading }

        // Gate the observer's collector after its initial scan has settled, then run an entire Manage Space import.
        gateableDispatcher.paused = true
        val id = requireNotNull(fixture.imports.beginPicking(ImportOrigin.MANAGE_SPACE))
        ownedId = id
        fixture.imports.acceptResult(id, ImportOrigin.MANAGE_SPACE) { testNar("incoming").inputStream() }
        ownerDriver.settle { !it.isLoading && it.ghosts.any { ghost -> ghost.directoryId == "incoming" } }

        assertEquals(SpaceMessage.ImportInstalled("incoming"), ownerStore.state.value.message)
        assertEquals(ImportState.Idle, fixture.imports.state.value)
        assertFalse(observerStore.state.value.ghosts.any { ghost -> ghost.directoryId == "incoming" })

        // Release the delayed collector; both stores converge and only the owner reports the result.
        gateableDispatcher.paused = false
        gateableDispatcher.flush()
        observerDriver.settle { !it.isLoading && it.ghosts.any { ghost -> ghost.directoryId == "incoming" } }

        assertTrue(ownerStore.state.value.ghosts.any { it.directoryId == "incoming" })
        assertTrue(observerStore.state.value.ghosts.any { it.directoryId == "incoming" })
        assertNull(observerStore.state.value.message)
        assertEquals(SpaceMessage.ImportInstalled("incoming"), ownerStore.state.value.message)
        observerScope.cancel()
    }

    @Test
    fun delayedFirstVersionCollectorEmissionStillTriggersRefresh() = runTest {
        val fixture = RuntimeFixture(folder.newFolder(), this, saved = "visitor")
        var ownedId: String? = null
        val (ownerStore, ownerDriver) = fixture.store(this, ownsAttempt = { it == ownedId })
        ownerDriver.settle { !it.isLoading }

        // Pause the observer dispatcher BEFORE construction so its first installationVersion emission
        // cannot run until after the initial scan settles AND the Manage Space import finishes.
        val gateableDispatcher = GateableDispatcher(StandardTestDispatcher(testScheduler))
        gateableDispatcher.paused = true
        val observerScope = CoroutineScope(SupervisorJob() + gateableDispatcher)
        val observerStore = ManageSpaceStore(
            fixture.coordinator,
            fixture.imports,
            backgroundScope,
            ImportPickerPort {},
            ClearAllDataPort { error("Unexpected reset") },
            observationScope = observerScope,
            ownsAttempt = { false }
        )
        val observerDriver = ReflexTestDriver(this, observerStore.state, observerStore::introspection)

        // Drain only the initial refresh() coroutine while holding back all init collectors.
        while (observerStore.state.value.isLoading) {
            gateableDispatcher.flushLast()
            runCurrent()
        }
        assertFalse(observerStore.state.value.ghosts.any { it.directoryId == "incoming" })

        val id = requireNotNull(fixture.imports.beginPicking(ImportOrigin.MANAGE_SPACE))
        ownedId = id
        fixture.imports.acceptResult(id, ImportOrigin.MANAGE_SPACE) { testNar("incoming").inputStream() }
        ownerDriver.settle { !it.isLoading && it.ghosts.any { ghost -> ghost.directoryId == "incoming" } }
        assertEquals(ImportState.Idle, fixture.imports.state.value)
        assertFalse(observerStore.state.value.ghosts.any { it.directoryId == "incoming" })

        // Release the held-back collectors: installationVersion's VERY FIRST emission is 1 (> 0),
        // which must trigger a refresh (would fail if drop(1) were used).
        gateableDispatcher.paused = false
        gateableDispatcher.flush()
        observerDriver.settle { !it.isLoading && it.ghosts.any { ghost -> ghost.directoryId == "incoming" } }

        assertTrue(observerStore.state.value.ghosts.any { it.directoryId == "incoming" })
        assertNull(observerStore.state.value.message)
        assertEquals(SpaceMessage.ImportInstalled("incoming"), ownerStore.state.value.message)
        observerScope.cancel()
    }

    @Test
    fun newScanCancelsSupersededScanAndNeverPublishesStaleRowsOrScanFailed() = runTest {
        val scans = AtomicInteger(0)
        val firstScanEntered = CompletableDeferred<Unit>()
        val releaseFirstScan = CompletableDeferred<Unit>()
        val firstScanCancelled = AtomicBoolean(false)
        val fixture = RuntimeFixture(
            folder.newFolder(),
            this,
            saved = "visitor",
            ensureBundled = {
                if (scans.incrementAndGet() == 1) {
                    firstScanEntered.complete(Unit)
                    try {
                        releaseFirstScan.await()
                    } catch (cancelled: CancellationException) {
                        firstScanCancelled.set(true)
                        throw cancelled
                    }
                }
            }
        )
        val (store, _) = fixture.store(this)
        runCurrent()
        assertTrue(firstScanEntered.isCompleted)
        assertTrue(store.state.value.isLoading)

        val id = requireNotNull(fixture.imports.beginPicking(ImportOrigin.STAGE))
        fixture.imports.acceptResult(id, ImportOrigin.STAGE) { testNar("incoming").inputStream() }
        runCurrent()

        assertTrue(firstScanCancelled.get())
        assertFalse(store.state.value.isLoading)
        assertNull(store.state.value.message)
        assertTrue(store.state.value.ghosts.any { it.directoryId == "incoming" })

        releaseFirstScan.complete(Unit)
        runCurrent()
        assertNull(store.state.value.message)
        assertTrue(store.state.value.ghosts.any { it.directoryId == "incoming" })
    }

    @Test
    fun cancellingObservationScopeCancelsInFlightScanPromptly() = runTest {
        val entered = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val fixture = RuntimeFixture(
            folder.newFolder(),
            this,
            saved = "visitor",
            ensureBundled = {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelled.set(true)
                    throw e
                }
            }
        )
        val observationScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        ManageSpaceStore(
            fixture.coordinator,
            fixture.imports,
            backgroundScope,
            ImportPickerPort {},
            ClearAllDataPort { error("Unexpected reset") },
            observationScope = observationScope
        )
        runCurrent()
        assertTrue(entered.isCompleted)
        observationScope.cancel()
        runCurrent()
        assertTrue(cancelled.get())
    }

    @Test
    fun cancellingObservationScopeCancelsSelectionRefreshIoInsideScan() = runTest {
        val selectionQueued = CompletableDeferred<Unit>()
        val selectionDispatcher = GateableDispatcher(StandardTestDispatcher(testScheduler)).apply {
            onPausedDispatch = { context ->
                selectionQueued.complete(Unit)
                context.job
            }
        }
        val fixture = RuntimeFixture(
            folder.newFolder(),
            this,
            saved = "visitor",
            runtimeIoDispatcher = selectionDispatcher
        )
        selectionDispatcher.paused = true
        val observationScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val store = ManageSpaceStore(
            fixture.coordinator,
            fixture.imports,
            backgroundScope,
            ImportPickerPort {},
            ClearAllDataPort { error("Unexpected reset") },
            observationScope = observationScope
        )
        runCurrent()
        assertTrue(selectionQueued.isCompleted)
        assertTrue(store.state.value.isLoading)

        observationScope.cancel()
        runCurrent()
        assertTrue(selectionDispatcher.dispatchedJobs.single().isCancelled)
        selectionDispatcher.paused = false
        selectionDispatcher.flush()
        runCurrent()
    }

    private class GateableDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        var paused = false
        var onPausedDispatch: ((CoroutineContext) -> kotlinx.coroutines.Job)? = null
        val dispatchedJobs = mutableListOf<kotlinx.coroutines.Job>()
        private val pending = mutableListOf<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) {
                onPausedDispatch?.invoke(context)?.let { dispatchedJobs += it }
                pending += context to block
            } else {
                delegate.dispatch(context, block)
            }
        }

        fun flush() {
            val copy = pending.toList()
            pending.clear()
            copy.forEach { (ctx, runnable) -> delegate.dispatch(ctx, runnable) }
        }

        fun flushLast() {
            val (ctx, runnable) = pending.removeAt(pending.lastIndex)
            delegate.dispatch(ctx, runnable)
        }
    }

    private class RuntimeFixture(
        files: File,
        scope: TestScope,
        saved: String,
        ensureBundled: suspend () -> Unit = {},
        beforeImport: suspend () -> Unit = {},
        runtimeIoDispatcher: CoroutineDispatcher? = null
    ) {
        val disk = StorageFixture(files, scope, ensureBundled = ensureBundled)
        val native = TestNativePort()
        val runtime: GhostRuntime
        val imports: ImportCoordinator
        val coordinator: GhostSpaceCoordinator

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
                ioDispatcher = runtimeIoDispatcher ?: disk.dispatcher,
                elapsedRealtime = { scope.testScheduler.currentTime }
            )
            val importer = GhostImporter(
                files, namespace = disk.namespace, awaitRecovery = beforeImport, ioDispatcher = disk.dispatcher
            )
            imports = ImportCoordinator(importer, runtime, scope.backgroundScope)
            coordinator = GhostSpaceCoordinator(disk.storage, runtime, imports)
        }

        fun store(
            scope: TestScope,
            clearAllData: ClearAllDataPort = ClearAllDataPort { throw AssertionError("Unexpected reset") },
            ownsAttempt: (String) -> Boolean = { true },
            picker: ImportPickerPort = ImportPickerPort {}
        ) = ManageSpaceStore(
            coordinator, imports, scope.backgroundScope, picker, clearAllData, ownsAttempt = ownsAttempt
        ).let { store ->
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
