package com.cattailsw.nanidroid.install

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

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
        val paths = Files.walk(attempt).use { it.iterator().asSequence().toList() }
        require(paths.none { PrivateFiles.isLinkOrSpecial(PrivateFiles.attributes(it)) }) {
            "Import staging contains a link"
        }
        paths.sortedByDescending { it.nameCount }.forEach { Files.delete(it) }
    }
}

/** Validates app-owned roots without resolving a symlink or Windows junction. */
internal class PrivateFiles(filesDir: File) {
    val path: Path = filesDir.toPath()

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

    companion object {
        fun attributes(path: Path): BasicFileAttributes =
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

        fun isDirectory(attrs: BasicFileAttributes): Boolean =
            attrs.isDirectory && !isLinkOrSpecial(attrs)

        fun isLinkOrSpecial(attrs: BasicFileAttributes): Boolean = attrs.isSymbolicLink || attrs.isOther
    }
}
