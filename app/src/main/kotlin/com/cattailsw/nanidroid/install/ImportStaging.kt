package com.cattailsw.nanidroid.install

import com.cattailsw.nanidroid.ghost.GhostLayout
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

internal enum class LinkPolicy { REFUSE, UNLINK }

/** Owns only private import-staging/attempt-* trees. */
internal class ImportStaging(
    filesDir: File,
    private val beforeCleanup: () -> Unit = {}
) {
    private val privateFiles = PrivateFiles(filesDir)
    private val root = privateFiles.path.resolve("import-staging")

    fun validatePrivateRoot() = privateFiles.validateRoot()

    fun recover() {
        validatePrivateRoot()
        if (!privateFiles.existingDirectory(root)) return
        Files.newDirectoryStream(root).use { children ->
            children.forEach { child ->
                if (child.fileName.toString().startsWith("attempt-")) deleteAttempt(child)
            }
        }
    }

    fun begin(): File {
        validatePrivateRoot()
        privateFiles.ensureDirectory(root)
        return Files.createDirectory(root.resolve("attempt-${UUID.randomUUID()}")).toFile()
    }

    fun cleanup(attempt: File) = deleteAttempt(attempt.toPath())

    private fun deleteAttempt(attempt: Path) {
        require(attempt.parent == root && attempt.fileName.toString().startsWith("attempt-")) {
            "Not an owned import attempt"
        }
        if (!Files.exists(attempt, LinkOption.NOFOLLOW_LINKS)) return
        beforeCleanup()
        require(privateFiles.existingDirectory(attempt)) {
            "Import attempt is linked or invalid"
        }
        privateFiles.deleteTree(attempt, LinkPolicy.REFUSE)
    }
}

/** Validates app-owned roots without resolving a symlink or Windows junction. */
internal class PrivateFiles(filesDir: File) {
    val path: Path = filesDir.toPath()
    val ghostRoot: Path get() = path.resolve(GhostLayout.GHOST_DIR_NAME)

    fun validateRoot() {
        val appRoot = requireNotNull(path.parent) { "Private files directory has no parent" }
        require(existingDirectory(appRoot) && existingDirectory(path)) { "Private files path is linked or invalid" }
    }

    fun existingDirectory(path: Path): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false
        require(isDirectory(attributes(path))) { "Private directory is linked or invalid: ${path.fileName}" }
        return true
    }

    fun ensureDirectory(path: Path) {
        try {
            Files.createDirectory(path)
        } catch (_: FileAlreadyExistsException) {
            check(existingDirectory(path))
        }
    }

    fun deleteTree(path: Path, linkPolicy: LinkPolicy, logger: Logger? = null) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        when (linkPolicy) {
            LinkPolicy.REFUSE -> {
                val paths = Files.walk(path).use { it.iterator().asSequence().toList() }
                require(paths.none { isLinkOrSpecial(attributes(it)) }) {
                    "Directory tree contains a link"
                }
                paths.sortedByDescending { it.nameCount }.forEach { Files.delete(it) }
            }
            LinkPolicy.UNLINK -> {
                var failed = false
                fun unlink(entry: Path) {
                    try {
                        Files.deleteIfExists(entry)
                    } catch (error: IOException) {
                        failed = true
                        logger?.log(Level.WARNING, "Unable to unlink staged entry", error)
                    }
                }
                Files.walkFileTree(
                    path,
                    object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (isDirectory(attrs)) return FileVisitResult.CONTINUE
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
        }
    }

    companion object {
        fun attributes(path: Path): BasicFileAttributes =
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

        fun isDirectory(attrs: BasicFileAttributes): Boolean =
            attrs.isDirectory && !isLinkOrSpecial(attrs)

        fun isLinkOrSpecial(attrs: BasicFileAttributes): Boolean = attrs.isSymbolicLink || attrs.isOther
    }
}
