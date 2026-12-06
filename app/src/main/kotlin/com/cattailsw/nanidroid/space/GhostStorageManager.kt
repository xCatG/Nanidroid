package com.cattailsw.nanidroid.space

import com.cattailsw.nanidroid.data.BootStateStore
import com.cattailsw.nanidroid.data.LastGhostStore
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import com.cattailsw.nanidroid.install.PrivateFiles
import com.cattailsw.nanidroid.runtime.BUNDLED_GHOST_ID
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The short lock is shared by delete and publication. Scans only read directory identities. */
class GhostStorageNamespace {
    internal val mutex = Mutex()
    private val next = AtomicLong()
    private val identities = ConcurrentHashMap<String, Identity>()
    private val pendingReconciliation = ConcurrentHashMap.newKeySet<String>()

    internal fun incarnation(id: String, attributes: BasicFileAttributes): Long =
        requireNotNull(
            identities.compute(id) { _, identity ->
                val key = attributes.fileKey()
                val created = attributes.creationTime()
                identity?.takeIf { it.key == key && it.created == created }
                    ?: Identity(key, created, next.incrementAndGet())
            }
        ).incarnation

    internal fun invalidate(id: String) {
        identities.remove(id)
    }

    internal fun hasPendingReconciliation(id: String): Boolean =
        id.lowercase(Locale.ROOT) in pendingReconciliation

    internal fun setPendingReconciliation(id: String, pending: Boolean) {
        val key = id.lowercase(Locale.ROOT)
        if (pending) pendingReconciliation.add(key) else pendingReconciliation.remove(key)
    }

    private data class Identity(val key: Any?, val created: FileTime, val incarnation: Long)
}

class GhostStorageManager(
    filesDir: File,
    private val installedGhosts: InstalledGhostRepository,
    private val ensureBundled: suspend () -> Unit,
    private val lastGhostStore: LastGhostStore,
    private val bootState: BootStateStore,
    private val evictDirectory: (File) -> Unit,
    private val namespace: GhostStorageNamespace,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val awaitRecovery: suspend () -> Unit = {}
) {
    private val files = PrivateFiles(filesDir)
    private val root = files.path.resolve("ghost")
    private val staging = files.path.resolve("delete-staging")
    private val logger = Logger.getLogger(GhostStorageManager::class.java.name)

    suspend fun scan(): GhostStorageSnapshot = withContext(ioDispatcher) {
        awaitRecovery()
        files.validateRoot()
        files.existingDirectory(root)
        bestEffort("Unable to ensure bundled ghost") { ensureBundled() }
        if (!files.existingDirectory(root)) return@withContext GhostStorageSnapshot(emptyList())
        Files.newDirectoryStream(root).use { children ->
            val ghosts = children.mapNotNull(::scanGhost).sortedBy { it.directoryId }
            GhostStorageSnapshot(Collections.unmodifiableList(ghosts))
        }
    }

    private fun scanGhost(path: Path): InstalledGhostSpace? {
        val id = path.fileName.toString()
        if (id.startsWith('.')) return null
        val attributes = try {
            PrivateFiles.attributes(path)
        } catch (_: NoSuchFileException) {
            return null
        } catch (error: IOException) {
            logger.log(Level.WARNING, "Unable to stat ghost directory", error)
            return null
        }
        if (!PrivateFiles.isDirectory(attributes)) return null
        val incarnation = namespace.incarnation(id, attributes)
        val descriptor = runCatching { installedGhosts.validate(id) }.getOrNull()
        val bundled = id.equals(BUNDLED_GHOST_ID, ignoreCase = true)
        if (bundled && descriptor == null) return null
        val measurement = measure(path)
        // Drop a row if the same name changed installations while it was being scanned.
        if (currentIncarnation(path) != incarnation) return null
        return InstalledGhostSpace(
            id, descriptor?.displayName ?: id, measurement.bytes,
            bundled, descriptor == null, measurement.partial, incarnation
        )
    }

    private fun currentIncarnation(path: Path): Long? = try {
        PrivateFiles.attributes(path).takeIf(PrivateFiles::isDirectory)
            ?.let { namespace.incarnation(path.fileName.toString(), it) }
    } catch (_: NoSuchFileException) {
        null
    }

    private data class Measurement(var bytes: Long = 0, var partial: Boolean = false)

    private fun measure(path: Path): Measurement {
        val result = Measurement()
        try {
            Files.walkFileTree(
                path,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) =
                        if (PrivateFiles.isDirectory(attrs)) FileVisitResult.CONTINUE
                        else FileVisitResult.SKIP_SUBTREE

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile && !attrs.isSymbolicLink && !attrs.isOther) {
                            result.bytes += attrs.size()
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        if (exc !is NoSuchFileException) result.partial = true
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null && exc !is NoSuchFileException) result.partial = true
                        return FileVisitResult.CONTINUE
                    }
                }
            )
        } catch (_: NoSuchFileException) {
            // A concurrent move may remove an entire subtree.
        } catch (error: IOException) {
            logger.log(Level.WARNING, "Unable to measure entire ghost", error)
            result.partial = true
        }
        return result
    }

    internal suspend fun matches(id: String, expected: Long): Boolean = withContext(ioDispatcher) {
        awaitRecovery()
        val path = removalPath(id) ?: return@withContext false
        files.validateRoot()
        files.existingDirectory(root) && currentIncarnation(path) == expected
    }

    internal suspend fun remove(
        id: String,
        expected: Long,
        onCommitted: suspend () -> Unit
    ): RemovalOutcome = withContext(NonCancellable + ioDispatcher) {
        awaitRecovery()
        val path = removalPath(id) ?: return@withContext RemovalOutcome.Changed
        val transaction = namespace.mutex.withLock {
            files.validateRoot()
            if (!files.existingDirectory(root) || currentIncarnation(path) != expected) {
                return@withContext RemovalOutcome.Changed
            }
            files.ensureDirectory(staging)
            val tx = Files.createDirectory(staging.resolve("tx-${UUID.randomUUID()}"))
            try {
                FileOutputStream(tx.resolve("meta.txt").toFile()).use { meta ->
                    meta.write("$expected\n$id".toByteArray(Charsets.UTF_8))
                    meta.fd.sync()
                }
                moveToStaging(path, tx.resolve("payload"))
            } catch (error: Exception) {
                if (!Files.exists(tx.resolve("payload"), NOFOLLOW_LINKS)) {
                    bestEffort("Unable to discard uncommitted ghost removal") { deleteTree(tx) }
                    throw error
                }
                logger.log(Level.WARNING, "Ghost move reported an error after publication", error)
            }
            namespace.invalidate(id)
            namespace.setPendingReconciliation(id, true)
            bestEffort("Unable to invalidate the removed ghost") { onCommitted() }
            reconcile(tx, id, path)
            tx
        }
        // Keep the journal until preferences are reconciled. Ordinary cleanup is off the publication lock.
        bestEffort("Unable to clean committed ghost removal") { cleanReconciled(transaction) }
        RemovalOutcome.Removed
    }

    suspend fun recoverInterruptedRemovals() = withContext(ioDispatcher) {
        files.validateRoot()
        if (!files.existingDirectory(staging)) return@withContext
        Files.newDirectoryStream(staging, "tx-*").use { transactions ->
            transactions.forEach { tx ->
                bestEffort("Unable to recover ghost removal") {
                    if (!files.existingDirectory(tx)) return@bestEffort
                    if (Files.exists(tx.resolve("reconciled"), NOFOLLOW_LINKS)) {
                        cleanReconciled(tx)
                    } else if (!Files.exists(tx.resolve("payload"), NOFOLLOW_LINKS)) {
                        deleteTree(tx)
                    } else {
                        val meta = tx.resolve("meta.txt")
                        require(PrivateFiles.attributes(meta).isRegularFile) { "Invalid removal journal" }
                        val contents = Files.newBufferedReader(meta).use { it.readText() }
                        val id = contents.substringAfter('\n', "")
                        require(contents.substringBefore('\n').toLongOrNull() != null) { "Invalid removal journal" }
                        val path = requireNotNull(removalPath(id))
                        namespace.mutex.withLock {
                            namespace.setPendingReconciliation(id, true)
                            reconcile(tx, id, path)
                        }
                        cleanReconciled(tx)
                    }
                }
            }
        }
    }

    private suspend fun reconcile(tx: Path, id: String, path: Path) {
        bestEffort("Unable to reconcile removed ghost") {
            synchronized(lastGhostStore) {
                if (lastGhostStore.read() == id) lastGhostStore.write(BUNDLED_GHOST_ID)
            }
            bootState.clearActivation(id)
            evictDirectory(path.toFile())
            Files.createFile(tx.resolve("reconciled"))
            namespace.setPendingReconciliation(id, false)
        }
    }

    private fun cleanReconciled(tx: Path) {
        if (!Files.exists(tx.resolve("reconciled"), NOFOLLOW_LINKS)) return
        deleteTree(tx.resolve("payload"))
        Files.deleteIfExists(tx.resolve("meta.txt"))
        Files.deleteIfExists(tx.resolve("reconciled"))
        Files.deleteIfExists(tx)
    }

    private fun moveToStaging(source: Path, payload: Path) {
        try {
            Files.move(source, payload, ATOMIC_MOVE)
        } catch (unsupported: AtomicMoveNotSupportedException) {
            if (Files.getFileStore(source) != Files.getFileStore(payload.parent)) throw unsupported
            Files.move(source, payload)
        }
    }

    private fun removalPath(id: String): Path? {
        if (id.isEmpty() || id.startsWith('.') || id.equals(BUNDLED_GHOST_ID, ignoreCase = true)) return null
        val path = root.resolve(id)
        return path.takeIf { it.parent == root && it.fileName.toString() == id }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        var failed = false
        fun unlink(entry: Path) {
            try {
                Files.deleteIfExists(entry)
            } catch (error: IOException) {
                failed = true
                logger.log(Level.WARNING, "Unable to unlink staged entry", error)
            }
        }
        Files.walkFileTree(
            path,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (PrivateFiles.isDirectory(attrs)) return FileVisitResult.CONTINUE
                    unlink(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    unlink(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    unlink(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    unlink(dir)
                    return FileVisitResult.CONTINUE
                }
            }
        )
        if (failed) throw IOException("Staged payload could not be removed in full")
    }

    private suspend fun bestEffort(message: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.log(Level.WARNING, message, error)
        }
    }
}
