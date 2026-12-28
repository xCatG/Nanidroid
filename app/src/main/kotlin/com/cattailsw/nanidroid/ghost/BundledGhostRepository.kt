package com.cattailsw.nanidroid.ghost

import com.cattailsw.nanidroid.engine.BuiltInShiori
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.logging.Logger
import java.util.zip.ZipInputStream

class BundledGhostRepository(
    private val openAsset: () -> InputStream,
    private val ghostRoot: File,
    private val expectedSha256: String = BUNDLED_SHA256
) {
    fun ensureInstalled(): File = synchronized(INSTALL_LOCK) {
        val live = File(ghostRoot, GhostLayout.BUNDLED_GHOST_ID)
        if (Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
            try {
                refreshBundledFiles(live)
            } catch (failure: IOException) {
                logger.warning("Bundled refresh failed; retaining installed content: ${failure.message}")
            }
            return live
        }
        require(ghostRoot.isDirectory || ghostRoot.mkdirs()) { "Cannot create ghost directory" }
        val staging = File(ghostRoot, ".nanidroid-staging")
        if (staging.exists()) deleteOwnedStaging(staging)
        require(staging.mkdir()) { "Cannot create staging directory" }
        try {
            val archive = verifiedArchive()
            ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name.replace('\\', '/')
                    require(
                        name.isNotEmpty() && !name.startsWith('/') &&
                            !name.contains(':') && name.split('/').none { it == ".." || it == "." }
                    ) {
                        "Unsafe bundled entry"
                    }
                    val destination = File(staging, name).canonicalFile
                    require(destination.toPath().startsWith(staging.canonicalFile.toPath())) {
                        "Bundled entry escapes staging"
                    }
                    if (entry.isDirectory) {
                        require(destination.isDirectory || destination.mkdirs()) { "Cannot create directory" }
                    } else {
                        val parent = requireNotNull(destination.parentFile)
                        require(parent.isDirectory || parent.mkdirs()) {
                            "Cannot create entry parent"
                        }
                        require(!destination.exists()) { "Duplicate bundled entry" }
                        destination.outputStream().use { zip.copyTo(it) }
                    }
                    zip.closeEntry()
                }
            }
            validate(staging)
            if (live.exists()) return live
            Files.move(staging.toPath(), live.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return live
        } finally {
            if (staging.exists()) deleteOwnedStaging(staging)
        }
    }

    fun load(root: File, language: String): BundledGhost = load(root, Locale.forLanguageTag(language))

    fun load(root: File, locale: Locale): BundledGhost {
        val install = DescriptorReader.read(File(root, "install.txt").readBytes())
        require(install["type"] == "ghost" && install["directory"] == GhostLayout.BUNDLED_GHOST_ID)
        val descriptor = DescriptorReader.read(File(root, "ghost/master/descript.txt").readBytes())
        val selected = BuiltInDictionaryLocale.bundledFolder(locale)
        val requestedContent = File(root, "ghost/master/$selected/content.txt")
        val contentFile = requestedContent.takeIf { it.isFile }
            ?: File(root, "ghost/master/ja/content.txt")
        val shell = File(root, "shell/master")
        val surfaces = shell.listFiles().orEmpty()
            .mapNotNull { file ->
                val id = SurfaceFileName.id(file.name)
                if (id != null && file.isFile) id to file else null
            }.toMap()
        return BundledGhost(
            directoryId = install.getValue("directory"),
            name = descriptor["name"].orEmpty(),
            sakuraName = descriptor["sakura.name"].orEmpty(),
            keroName = descriptor["kero.name"].orEmpty(),
            surfaces = surfaces,
            content = boundedBytes(contentFile).toString(Charsets.UTF_8),
            shellDirectory = shell,
            sakuraName2 = DescriptorReader.sakuraName2(descriptor),
            ghostRoot = root,
            hasBundledPortrait = surfaces[0]?.let { isBundledPortrait(shell, it) } == true
        )
    }

    private fun isBundledPortrait(shell: File, file: File): Boolean = try {
        ShellFiles.isDirectChild(shell, file) && when (file.length()) {
            993994L -> hashFile(file) == PORTRAIT_SHA256
            SQUARE_BYTES -> hashFile(file) == SQUARE_HASHES.getValue(PORTRAIT)
            else -> false
        }
    } catch (failure: IOException) {
        logger.warning("Cannot identify bundled portrait: ${failure.message}")
        false
    }

    private fun validate(root: File) {
        val install = DescriptorReader.read(File(root, "install.txt").readBytes())
        require(install["type"] == "ghost" && install["directory"] == GhostLayout.BUNDLED_GHOST_ID) {
            "Bundled install descriptor mismatch"
        }
        require(File(root, "ghost/master/descript.txt").isFile)
        require(File(root, "shell/master/surface0000.png").isFile)
        require(File(root, "shell/master/surface0010.png").isFile)
        for (path in MANAGED_PATHS) {
            val file = File(root, path)
            require(file.isFile)
            val entries = BuiltInShiori.dictionaryEntries(boundedBytes(file).toString(Charsets.UTF_8)).keys
            require(ARCHIVE_REQUIRED.all { it in entries }) { "Incomplete shipped dictionary" }
        }
    }

    private fun deleteOwnedStaging(staging: File) {
        Files.walk(staging.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun verifiedArchive(): ByteArray = openAsset().use { it.readBytes() }.also {
        require(sha256(it).equals(expectedSha256, ignoreCase = true)) { "Bundled ghost hash mismatch" }
    }

    private fun boundedBytes(file: File): ByteArray =
        ShellFiles.readAtMost(file, CONTENT_LIMIT, "Bundled content exceeds 64 KiB")

    /** Checks every fixed path component without following links, before any refresh writes. */
    private fun confined(root: File, relative: String): File {
        require(
            Files.readAttributes(
                ghostRoot.toPath(), BasicFileAttributes::class.java,
                NOFOLLOW_LINKS
            ).isDirectory
        ) { "Invalid ghost root" }
        val base = ghostRoot.canonicalFile.toPath()
        var file = root
        val parts = listOf("") + relative.split('/').filter { it.isNotEmpty() }
        for ((index, part) in parts.withIndex()) {
            if (part.isNotEmpty()) file = File(file, part)
            require(file.canonicalFile.toPath().startsWith(base)) { "Bundled path escapes root" }
            if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
                val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                require(
                    !attributes.isSymbolicLink && (
                        if (index == parts.lastIndex)
                            attributes.isRegularFile else attributes.isDirectory
                        )
                ) { "Unsafe bundled path" }
            }
        }
        return file
    }

    private fun installedIdentity(root: File): Boolean {
        val install = confined(root, "install.txt")
        val descriptor = confined(root, "ghost/master/descript.txt")
        if (!install.exists() || !descriptor.exists()) return false
        val manifest = DescriptorReader.read(boundedBytes(install))
        val fields = DescriptorReader.read(boundedBytes(descriptor))
        return manifest["type"] == "ghost" && manifest["directory"] == GhostLayout.BUNDLED_GHOST_ID &&
            fields["id"] == GhostLayout.BUNDLED_GHOST_ID && fields["shiori"] == "Nanidroid"
    }

    private fun hashFile(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun refreshBundledFiles(root: File) {
        if (!installedIdentity(root)) return
        MANAGED_PATHS.forEach { confined(root, it) }
        val archive = verifiedArchive()
        try {
            refreshShell(root, archive)
        } catch (failure: Exception) {
            logger.warning("Skipping shell refresh: ${failure.message}")
        }
        val replacement = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name in MANAGED_PATHS) {
                    require(entry.name !in replacement) { "Duplicate managed dictionary" }
                    replacement[entry.name] = ShellFiles.readAtMost(
                        zip, CONTENT_LIMIT,
                        "Bundled content exceeds 64 KiB"
                    )
                }
                zip.closeEntry()
            }
        }
        require(replacement.keys == MANAGED_PATHS) { "Missing managed dictionary" }
        for (path in MANAGED_PATHS) {
            val target = confined(root, path)
            val before = target.takeIf { it.exists() }?.let(::hashFile)
            val bytes = replacement.getValue(path)
            val newHash = sha256(bytes)
            if (before == newHash || (before != null && before != PREVIOUS_HASHES[path])) continue
            val parent = requireNotNull(target.parentFile)
            require(parent.isDirectory || parent.mkdirs()) { "Cannot create dictionary parent" }
            confined(root, path)
            val temporary = Files.createTempFile(parent.toPath(), ".nanidroid-dictionary-", ".tmp")
            try {
                Files.newOutputStream(temporary).use { it.write(bytes) }
                check(installedIdentity(root)) { "Bundled identity changed during refresh" }
                val checked = confined(root, path)
                val current = checked.takeIf { it.exists() }?.let(::hashFile)
                if (current != before) continue // A newly customized dictionary remains authoritative.
                Files.move(
                    temporary, checked.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    // Publish the portrait last. Its old hash makes interrupted additions retryable.
    private fun refreshShell(root: File, archive: ByteArray) {
        val portrait = confined(root, SHELL + PORTRAIT)
        val before = when (portrait.length()) {
            64861L -> OLD_PORTRAIT_SHA256
            SQUARE_BYTES -> SQUARE_HASHES.getValue(PORTRAIT)
            else -> return
        }
        if (hashFile(portrait) != before) return
        val shell = requireNotNull(portrait.parentFile)
        val shipped = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || !entry.name.startsWith(SHELL)) continue
                val name = entry.name.removePrefix(SHELL)
                require(name.isNotBlank() && '/' !in name && '\\' !in name && name !in listOf(".", ".."))
                shipped[name] = zip.readBytes()
            }
        }
        val files = shell.listFiles() ?: return
        val existing = files.map { it.name }.toSet()
        if (!existing.containsAll(listOf("descript.txt", "surface0010.png"))) return
        // A missing square-shell layer may be an intentional deletion.
        if (before != OLD_PORTRAIT_SHA256 && !existing.containsAll(shipped.keys)) return
        val replacements = mutableMapOf(PORTRAIT to before)
        for (file in files) {
            val name = file.name
            if (name == PORTRAIT) continue
            val bytes = shipped[name]
            if (bytes == null) {
                if (name.startsWith("surface", ignoreCase = true) || name.endsWith(".pna", ignoreCase = true)) return
                continue
            }
            if (!ShellFiles.isDirectChild(shell, file)) return
            val digest = hashFile(file)
            if (digest == sha256(bytes)) continue
            if (digest != SQUARE_HASHES[name]) return
            replacements[name] = digest
        }

        val changes = (shipped.keys - existing) + replacements.keys
        // Finish every write before publishing so a full disk cannot leave mismatched overlays.
        val staged = linkedMapOf<String, java.nio.file.Path>()
        try {
            for (name in (changes - PORTRAIT).sortedBy { it == "surfaces.txt" } + PORTRAIT) {
                val temporary = Files.createTempFile(shell.toPath(), ".nanidroid-shell-", ".tmp")
                staged[name] = temporary
                Files.write(temporary, shipped.getValue(name))
            }
            for ((name, temporary) in staged) {
                val target = confined(root, SHELL + name).toPath()
                if (!installedIdentity(root)) return
                if (hashFile(confined(root, SHELL + PORTRAIT)) != before) return
                val expected = replacements[name]
                if (expected != null) {
                    if (hashFile(target.toFile()) != expected) return
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.move(temporary, target)
                }
            }
        } finally {
            staged.values.forEach { Files.deleteIfExists(it) }
        }
    }

    companion object {
        private val logger = Logger.getLogger(BundledGhostRepository::class.java.name)
        const val BUNDLED_SHA256 = "c9584af8e024022ffd29c71bee2299c8ecc443fa7439eae3c6552d86bf90d39e"
        private const val SHELL = "shell/master/"
        private const val PORTRAIT = "surface0000.png"
        private const val PORTRAIT_SHA256 = "d75a36222cc16776a5eea909993b509881e6c3e8ccdd2664e409a37877be72fa"
        private const val SQUARE_BYTES = 841482L
        private val SQUARE_HASHES = mapOf(
            "surface0000.png" to "830d5bd60bef4385e886bae7f2496a8ba3089de3023ff2b859305fc44000e958",
            "surface0100.png" to "c46131e2295016aff9d56a877c62c5080c072e595b681b6ee2ca9620bf731dee",
            "surface0101.png" to "18c1bf9040bb62ad4cbe6875e53f1665ad97003162df51b418fd83701a2c381f",
            "surface0102.png" to "6dac28884da1cdbff0696d1ce6a4415908bff25c308bc303d406aab2e8e1005c",
            "surface0110.png" to "a80a484fec5d8e283265d83ec6c4c12a3a62aeb9be97e731af9d82c2183c2dfb",
            "surface0111.png" to "f97f8f60509db2a679c2d7e62daac548435641edb8fcb409f099236ad5b77c68",
            "surface0112.png" to "aa0e4bde10e717bf85ea9f1d64ff8f391d4bf06e4f86599b8b917bd31d347e49",
            "surface0113.png" to "8e9fb4ce28c4cb5bec63012cab338d375140309328428fead108e2d8a1b5719a",
            "surfaces.txt" to "9b5241e75e098925c4e1d30935f4a4b806f39ba28553736d36150f94c2363815"
        )
        private const val OLD_PORTRAIT_SHA256 = "5c1c95e3f0c7de16d279c92d8ea5de01e4a80771bb270226588c8d1bd4316c9f"
        private const val CONTENT_LIMIT = 64 * 1024
        private val MANAGED_PATHS = linkedSetOf(
            "ghost/master/en/content.txt",
            "ghost/master/ja/content.txt", "ghost/master/zh-TW/content.txt"
        )
        private val ARCHIVE_REQUIRED = setOf(
            "OnFirstBoot", "OnBoot", "OnClose",
            "OnGhostChanging", "OnGhostChanged", "OnMouseClick@r3=0", "OnMouseClick@r3=1",
            "OnMouseClick@r3=1@debug", "OnNanidroidHelp", "OnNanidroidIntro",
            "OnNanidroidImportHelp", "OnNanidroidInteractionHelp", "OnNanidroidTools",
            "OnNanidroidTools@debug", "OnNanidroidDismiss", "OnNanidroidOpenGhosts",
            "OnNanidroidOpenAbout", "OnNanidroidOpenDebug"
        )
        private val PREVIOUS_HASHES = mapOf(
            "ghost/master/en/content.txt" to "b4621c0532d0027a539aecfadd85448b2167d9671f0f9c78239735b302b67f0c",
            "ghost/master/ja/content.txt" to "3b1fbeee59cb47e1e015fe41535218ec9a778444be2dc98d145b91df85b36002"
        )
        private val INSTALL_LOCK = Any()
    }
}
