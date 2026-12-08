package com.cattailsw.nanidroid.space

import com.cattailsw.nanidroid.data.BootStateStore
import com.cattailsw.nanidroid.data.LastGhostStore
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import com.cattailsw.nanidroid.install.GhostImporter
import com.cattailsw.nanidroid.install.ImportOutcome
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class GhostStorageManagerTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun scansCorruptDirectoriesAndKeepsSelectionAndOnboardingReconciled() = runTest {
        val fixture = StorageFixture(folder.newFolder(), this)
        val corrupt = fixture.root.resolve("corrupt").apply { mkdirs() }
        corrupt.resolve("saved.dat").writeBytes(ByteArray(33))
        fixture.root.resolve(".nanidroid-staging").mkdir()
        fixture.install("nanidroid")
        fixture.last.write("corrupt")
        fixture.boot.recordActivation("corrupt")
        fixture.boot.consumeOnboarding()

        val rows = fixture.storage.scan().ghosts
        assertEquals(listOf("corrupt", "nanidroid"), rows.map { it.directoryId })
        assertTrue(rows.first().isCorrupted)
        assertEquals(33L, rows.first().bytes)
        assertFalse(rows.last().isRemovable)
        assertEquals(RemovalOutcome.Removed, fixture.storage.remove("corrupt", rows.first().incarnation) {})
        assertFalse(corrupt.exists())
        assertEquals("nanidroid", fixture.last.read())
        assertTrue(fixture.boot.recordActivation("corrupt"))
        assertFalse(fixture.boot.consumeOnboarding())
        assertEquals(listOf(corrupt), fixture.evicted)

        corrupt.mkdirs()
        assertNotEquals(rows.first().incarnation, fixture.storage.scan().ghosts.first().incarnation)
        assertEquals(RemovalOutcome.Changed, fixture.storage.remove("corrupt", rows.first().incarnation) {})
        assertTrue(corrupt.exists())
    }

    @Test
    fun recoversCommittedPayloadAndDiscardsUncommittedJournal() = runTest {
        val fixture = StorageFixture(folder.newFolder(), this)
        val staging = fixture.files.resolve("delete-staging")
        val committed = staging.resolve("tx-committed").apply { mkdirs() }
        val uncommitted = staging.resolve("tx-uncommitted").apply { mkdirs() }
        committed.resolve("meta.txt").writeText("87\nremoved")
        committed.resolve("payload").mkdir()
        committed.resolve("payload/save").writeText("private data")
        uncommitted.resolve("meta.txt").writeText("31\nkeep")
        fixture.install("keep")
        fixture.last.write("removed")
        fixture.boot.recordActivation("removed")
        fixture.boot.recordActivation("keep")

        fixture.storage.recoverInterruptedRemovals()
        assertTrue(staging.listFiles().orEmpty().isEmpty())
        assertTrue(fixture.root.resolve("keep").isDirectory)
        assertTrue(fixture.boot.recordActivation("removed"))
        assertFalse(fixture.boot.recordActivation("keep"))
        assertEquals("nanidroid", fixture.last.read())
        assertEquals(listOf(fixture.root.resolve("removed")), fixture.evicted)
    }

    @Test
    fun scanAndRemovalCanProceedWhileImportHasAnUnpublishedArchive() = runTest {
        val fixture = StorageFixture(folder.newFolder(), this)
        fixture.install("installed")
        val importer = GhostImporter(
            fixture.files, namespace = fixture.namespace, ioDispatcher = fixture.dispatcher
        )
        val validated = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val importing = async {
            importer.importArchive({ testNar("incoming").inputStream() }) {
                validated.complete(Unit)
                publish.await()
            }
        }
        runCurrent()
        assertTrue(validated.isCompleted)
        try {
            val row = fixture.storage.scan().ghosts.single()
            assertEquals("installed", row.directoryId)
            assertEquals(RemovalOutcome.Removed, fixture.storage.remove("installed", row.incarnation) {})
        } finally {
            publish.complete(Unit)
        }
        assertEquals(ImportOutcome.Installed("incoming"), importing.await())
        assertEquals("incoming", fixture.storage.scan().ghosts.single().directoryId)
    }

    @Test
    fun recoveryOnlySweepsReconciledPayloadAfterSameIdReinstall() = runTest {
        val fixture = StorageFixture(folder.newFolder(), this)
        val tx = fixture.files.resolve("delete-staging/tx-reconciled").apply { mkdirs() }
        tx.resolve("meta.txt").writeText("1\nvisitor")
        tx.resolve("reconciled").createNewFile()
        tx.resolve("payload").mkdir()
        fixture.install("visitor")
        fixture.last.write("visitor")
        fixture.boot.recordActivation("visitor")

        fixture.storage.recoverInterruptedRemovals()

        assertFalse(tx.exists())
        assertTrue(fixture.root.resolve("visitor").isDirectory)
        assertEquals("visitor", fixture.last.read())
        assertFalse(fixture.boot.recordActivation("visitor"))
        assertTrue(fixture.evicted.isEmpty())
    }

    @Test
    fun importCannotReplaceAnUnreconciledRemovalAndGetsANewIncarnationAfterRecovery() = runTest {
        var blockReconciliation = true
        val fixture = StorageFixture(folder.newFolder(), this) {
            check(!blockReconciliation) { "Cache eviction failed" }
        }
        val installed = fixture.install("visitor")
        val old = fixture.storage.scan().ghosts.single()
        val importer = GhostImporter(fixture.files, namespace = fixture.namespace, ioDispatcher = fixture.dispatcher)

        assertEquals(RemovalOutcome.Removed, fixture.storage.remove("visitor", old.incarnation) {})
        assertFalse(installed.exists())
        assertEquals(ImportOutcome.Refused("VISITOR"), importer.importArchive({ testNar("VISITOR").inputStream() }) {})

        blockReconciliation = false
        fixture.storage.recoverInterruptedRemovals()
        val reimported = importer.importArchive({ testNar("visitor").inputStream() }) {}
        assertEquals(ImportOutcome.Installed("visitor"), reimported)
        assertNotEquals(old.incarnation, fixture.storage.scan().ghosts.single().incarnation)
        assertEquals(RemovalOutcome.Changed, fixture.storage.remove("visitor", old.incarnation) {})
        assertTrue(installed.isDirectory)
    }

    @Test
    fun scanAndRemovalTreatSymlinksAsLeaves() = runTest {
        val fixture = StorageFixture(folder.newFolder(), this)
        val outside = folder.newFolder("outside")
        outside.resolve("keep").writeBytes(ByteArray(20))
        val corrupt = fixture.root.resolve("corrupt").apply { mkdirs() }
        try {
            Files.createSymbolicLink(corrupt.resolve("link").toPath(), outside.toPath())
            Files.createSymbolicLink(fixture.root.resolve("linked-ghost").toPath(), outside.toPath())
        } catch (error: Exception) {
            assumeNoException("Creating links requires platform support", error)
        }

        val row = fixture.storage.scan().ghosts.single()
        assertEquals(0L, row.bytes)
        assertEquals(RemovalOutcome.Removed, fixture.storage.remove("corrupt", row.incarnation) {})
        assertTrue(outside.resolve("keep").isFile)
    }

    @Test
    fun sweepReconciledRemovalsNeverTouchesConcurrentLiveRemovalTransaction() = runTest {
        val enteredBeforeMove = CompletableDeferred<Unit>()
        val releaseMove = CompletableDeferred<Unit>()
        val fixture = StorageFixture(
            folder.newFolder(),
            this,
            beforeMove = {
                enteredBeforeMove.complete(Unit)
                releaseMove.await()
            }
        )
        val staging = fixture.files.resolve("delete-staging")
        val interrupted = staging.resolve("tx-interrupted").apply { mkdirs() }
        interrupted.resolve("meta.txt").writeText("1\nold")
        interrupted.resolve("payload").mkdir()
        interrupted.resolve("payload/save.dat").writeText("old save")
        val liveDir = fixture.install("live")
        val liveRow = fixture.storage.scan().ghosts.single()

        val toSweep = fixture.storage.reconcileInterruptedRemovals()
        assertEquals(listOf(interrupted.toPath()), toSweep)
        assertTrue(interrupted.resolve("reconciled").isFile)
        assertTrue(interrupted.resolve("payload/save.dat").isFile)

        // Start a real remove() and pause after meta.txt is written, before moveToStaging runs.
        val liveRemoval = async { fixture.storage.remove("live", liveRow.incarnation) {} }
        runCurrent()
        assertTrue(enteredBeforeMove.isCompleted)
        assertFalse(liveRemoval.isCompleted)
        val liveTx = staging.listFiles()!!.single { it != interrupted }
        assertTrue(liveTx.resolve("meta.txt").isFile)
        assertFalse(liveTx.resolve("payload").exists())

        fixture.storage.sweepReconciledRemovals(toSweep)
        assertFalse(interrupted.exists())
        assertTrue(liveTx.resolve("meta.txt").isFile)

        releaseMove.complete(Unit)
        assertEquals(RemovalOutcome.Removed, liveRemoval.await())
        assertFalse(liveDir.exists())
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun removeWithCleanupScopeReturnsRemovedBeforeBackgroundPayloadSweep() = runTest {
        val queued = mutableListOf<Runnable>()
        val deferredDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued += block
            }
        }
        val cleanupScope = CoroutineScope(SupervisorJob() + deferredDispatcher)
        val fixture = StorageFixture(folder.newFolder(), this, cleanupScope = cleanupScope)
        val victim = fixture.install("victim")
        victim.resolve("saved.dat").writeText("data")
        val row = fixture.storage.scan().ghosts.single()

        assertEquals(RemovalOutcome.Removed, fixture.storage.remove("victim", row.incarnation) {})
        assertFalse(victim.exists())
        val staging = fixture.files.resolve("delete-staging")
        val tx = staging.listFiles()!!.single()
        assertTrue(tx.resolve("reconciled").isFile)
        assertTrue(tx.resolve("payload/saved.dat").isFile)
        assertEquals(1, queued.size)

        queued.single().run()
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }
}

internal class StorageFixture(
    val files: File,
    scope: TestScope,
    ensureBundled: suspend () -> Unit = {},
    cleanupScope: CoroutineScope? = null,
    beforeMove: suspend () -> Unit = {},
    beforeEviction: () -> Unit = {}
) {
    val root = files.resolve("ghost").apply { mkdir() }
    val repository = InstalledGhostRepository(root)
    val namespace = GhostStorageNamespace()
    val evicted = mutableListOf<File>()
    val boot = MemoryBoot()
    val last = MemoryLast()
    val dispatcher = StandardTestDispatcher(scope.testScheduler)
    val storage = GhostStorageManager(
        files, repository, ensureBundled, last, boot,
        {
            beforeEviction()
            evicted.add(it)
        },
        namespace, dispatcher, cleanupScope = cleanupScope, beforeMove = beforeMove
    )

    fun install(id: String, native: Boolean = false): File {
        val directory = root.resolve(id)
        directory.resolve("shell/master").mkdirs()
        val master = directory.resolve("ghost/master").apply { mkdirs() }
        val engine = if (native) "satori.dll" else "unsupported.dll"
        master.resolve("descript.txt").writeText("name,$id\nsakura.name,$id\nshiori,$engine\n")
        return directory
    }

    class MemoryBoot : BootStateStore {
        private val activated = mutableSetOf<String>()
        private var onboarding = true

        override suspend fun recordActivation(directoryId: String): Boolean = activated.add(directoryId)

        override suspend fun clearActivation(directoryId: String) {
            activated.remove(directoryId)
        }

        override suspend fun consumeOnboarding(): Boolean = onboarding.also { onboarding = false }
    }

    class MemoryLast : LastGhostStore {
        private var id: String? = null

        override fun read(): String? = id

        override fun write(directoryId: String) {
            id = directoryId
        }
    }
}
