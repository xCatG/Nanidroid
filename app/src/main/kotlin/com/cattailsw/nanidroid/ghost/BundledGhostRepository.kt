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
            ghostRoot = root
        )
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

    private class ShippedFiles {
        val dictionaries = mutableMapOf<String, ByteArray>()
        val shell = mutableMapOf<String, ByteArray>()
    }

    private fun shippedFiles(includeShell: Boolean): ShippedFiles {
        val archive = verifiedArchive()
        val files = ShippedFiles()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name in MANAGED_PATHS || entry.name in MANZAI_PATHS) {
                    require(entry.name !in files.dictionaries) { "Duplicate managed dictionary" }
                    files.dictionaries[entry.name] = ShellFiles.readAtMost(
                        zip, CONTENT_LIMIT,
                        "Bundled content exceeds 64 KiB"
                    )
                } else if (includeShell && !entry.isDirectory && entry.name.startsWith(SHELL)) {
                    val name = entry.name.removePrefix(SHELL)
                    require(name.isNotBlank() && '/' !in name && '\\' !in name && name !in listOf(".", ".."))
                    require(name !in files.shell)
                    files.shell[name] = zip.readBytes()
                }
                zip.closeEntry()
            }
        }
        require(files.dictionaries.keys.containsAll(MANAGED_PATHS)) { "Missing managed dictionary" }
        return files
    }

    /** Optional dialogue is only safe when all referenced layers and the stock menu are available. */
    internal fun wardrobeScripts(root: File, locale: Locale): String? {
        return try {
            if (root != File(ghostRoot, GhostLayout.BUNDLED_GHOST_ID) || !installedIdentity(root)) return null
            val folder = BuiltInDictionaryLocale.bundledFolder(locale)
            val content = "ghost/master/$folder/content.txt"
            val scripts = "ghost/master/$folder/manzai.txt"
            val shipped = shippedFiles(includeShell = true)
            if (scripts !in shipped.dictionaries || !shipped.shell.keys.containsAll(OUTFIT_BASES)) return null
            val menu = boundedBytes(confined(root, content))
            if (!menu.contentEquals(shipped.dictionaries.getValue(content))) return null
            val shell = requireNotNull(confined(root, SHELL + PORTRAIT).parentFile)
            val existing = matchingFiles(shell, shipped.shell, emptyMap()) ?: return null
            if (!existing.containsAll(shipped.shell.keys)) return null
            boundedBytes(confined(root, scripts)).toString(Charsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (failure: Exception) {
            logger.warning("Skipping optional wardrobe dialogue: ${failure.message}")
            null
        }
    }

    private fun refreshBundledFiles(root: File) {
        if (!installedIdentity(root)) return
        MANAGED_PATHS.forEach { confined(root, it) }
        val marker = try {
            upgradeMarker(root)
        } catch (failure: Exception) {
            logger.warning("Skipping shell refresh: ${failure.message}")
            null
        }
        val shipped = shippedFiles(includeShell = marker != null)
        if (marker != null) {
            try {
                refreshShell(root, shipped.shell, marker)
            } catch (failure: Exception) {
                logger.warning("Skipping shell refresh: ${failure.message}")
            }
        }
        for (path in MANAGED_PATHS) refreshDictionary(root, path, shipped.dictionaries.getValue(path))
        for (path in MANZAI_PATHS) {
            val bytes = shipped.dictionaries[path] ?: continue
            try {
                refreshDictionary(root, path, bytes)
            } catch (failure: Exception) {
                logger.warning("Skipping optional dialogue install: ${failure.message}")
            }
        }
    }

    private fun refreshDictionary(root: File, path: String, bytes: ByteArray) {
        val target = confined(root, path)
        val before = target.takeIf { it.exists() }?.let(::hashFile)
        if (before == sha256(bytes) || (before != null && before != PREVIOUS_HASHES[path])) return
        val parent = requireNotNull(target.parentFile)
        require(parent.isDirectory || parent.mkdirs()) { "Cannot create dictionary parent" }
        confined(root, path)
        val temporary = Files.createTempFile(parent.toPath(), ".nanidroid-dictionary-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { it.write(bytes) }
            check(installedIdentity(root)) { "Bundled identity changed during refresh" }
            val checked = confined(root, path)
            if (before == null) {
                Files.move(temporary, checked.toPath())
            } else if (hashFile(checked) == before) {
                Files.move(
                    temporary, checked.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    // Commit the file that identifies the old release last, so partial additions can resume.
    private fun upgradeMarker(root: File): String? {
        val portrait = confined(root, SHELL + PORTRAIT)
        if (portrait.length() == 64861L && hashFile(portrait) == OLD_PORTRAIT_SHA256) return PORTRAIT
        val definitions = confined(root, SHELL + DEFINITIONS)
        if (definitions.length() == 1272L && hashFile(definitions) == WAIST_DEFINITIONS_SHA256) return DEFINITIONS
        return null
    }

    /** Returns the installed names only if all existing shell assets are recognized. */
    private fun matchingFiles(
        shell: File, shipped: Map<String, ByteArray>, previous: Map<String, String>
    ): Set<String>? {
        val files = shell.listFiles() ?: return null
        for (file in files) {
            val name = file.name
            val bytes = shipped[name]
            if (bytes == null) {
                if (name.startsWith("surface", ignoreCase = true) || name.endsWith(".pna", ignoreCase = true)) {
                    return null
                }
                continue
            }
            if (!ShellFiles.isDirectChild(shell, file)) return null
            val digest = hashFile(file)
            if (digest != previous[name] && digest != sha256(bytes)) return null
        }
        return files.mapTo(mutableSetOf()) { it.name }
    }

    private fun refreshShell(root: File, shipped: Map<String, ByteArray>, marker: String) {
        val shell = requireNotNull(confined(root, SHELL + marker).parentFile)
        val previous = if (marker == PORTRAIT) {
            mapOf(
                DEFINITIONS to WAIST_DEFINITIONS_SHA256,
                COMPANION to OLD_COMPANION_SHA256,
                PORTRAIT to OLD_PORTRAIT_SHA256
            )
        } else {
            mapOf(DEFINITIONS to WAIST_DEFINITIONS_SHA256)
        }
        val existing = matchingFiles(shell, shipped, previous) ?: return
        if (!existing.containsAll(listOf("descript.txt", COMPANION, PORTRAIT))) return
        // A layer missing from a released shell may be an intentional deletion.
        if (marker == DEFINITIONS && !existing.containsAll(WAIST_PATCHES)) return
        val additions = (shipped.keys - existing).sortedBy { it == DEFINITIONS }
        val replacements = previous.filter { (name, hash) ->
            name in existing && hashFile(confined(root, SHELL + name)) == hash
        }
        if (marker !in replacements) return
        // Finish every write before publishing so a full disk cannot leave mismatched overlays.
        val staged = linkedMapOf<String, java.nio.file.Path>()
        try {
            for (name in additions + replacements.keys) {
                val temporary = Files.createTempFile(shell.toPath(), ".nanidroid-shell-", ".tmp")
                staged[name] = temporary
                Files.write(temporary, shipped.getValue(name))
            }
            for ((name, temporary) in staged) {
                val target = confined(root, SHELL + name).toPath()
                if (!installedIdentity(root) || hashFile(confined(root, SHELL + marker)) != previous[marker]) return
                if (name in replacements) {
                    if (name != marker && hashFile(target.toFile()) != replacements[name]) return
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
        const val BUNDLED_SHA256 = "b1d9f1d532be6955bf26ddd64dda29a1d341dead8e7eb18cfed5c4e75941257a"
        private const val SHELL = "shell/master/"
        private const val PORTRAIT = "surface0000.png"
        private const val COMPANION = "surface0010.png"
        private const val DEFINITIONS = "surfaces.txt"
        private const val WAIST_DEFINITIONS_SHA256 = "edd6ea6a3695d35f3f67ce228ce882b54c05a4a3866d918161d8d8d8d44a22ed"
        private val WAIST_PATCHES = listOf(
            "surface0100.png", "surface0101.png", "surface0102.png",
            "surface0110.png", "surface0111.png", "surface0112.png", "surface0113.png"
        )
        private val OUTFIT_BASES = setOf(PORTRAIT, "surface0300.png", "surface0400.png", DEFINITIONS)
        private const val OLD_COMPANION_SHA256 = "f2358bab6b34ac088ff6db3f73e39b9c7143ad627f7015a6efd49aaae7d56d53"
        private const val OLD_PORTRAIT_SHA256 = "5c1c95e3f0c7de16d279c92d8ea5de01e4a80771bb270226588c8d1bd4316c9f"
        private const val CONTENT_LIMIT = 64 * 1024
        private val MANAGED_PATHS = linkedSetOf(
            "ghost/master/en/content.txt",
            "ghost/master/ja/content.txt", "ghost/master/zh-TW/content.txt"
        )
        private val MANZAI_PATHS = MANAGED_PATHS.map { it.removeSuffix("content.txt") + "manzai.txt" }
        private val ARCHIVE_REQUIRED = setOf(
            "OnFirstBoot", "OnBoot", "OnClose",
            "OnGhostChanging", "OnGhostChanged", "OnMouseClick@r3=0", "OnMouseClick@r3=1",
            "OnMouseClick@r3=1@debug", "OnNanidroidHelp", "OnNanidroidIntro",
            "OnNanidroidImportHelp", "OnNanidroidInteractionHelp", "OnNanidroidTools",
            "OnNanidroidTools@debug", "OnNanidroidDismiss", "OnNanidroidOpenGhosts",
            "OnNanidroidOpenAbout", "OnNanidroidOpenDebug"
        )
        private val PREVIOUS_HASHES = mapOf(
            "ghost/master/en/manzai.txt" to "082496fc6ab70c8306bedbaea6348b93769e2638b18e2af911d1a948712bfc9e",
            "ghost/master/ja/manzai.txt" to "cd559d07bbf36cce9135300a61f5b9140b3be21a6ac4bb95319e878db4e2065e",
            "ghost/master/zh-TW/manzai.txt" to "efb0f0e0d1af00470700c7f67e9e02d3099165613d3ebd901ec0d4192323e014",
            "ghost/master/en/content.txt" to "b4621c0532d0027a539aecfadd85448b2167d9671f0f9c78239735b302b67f0c",
            "ghost/master/ja/content.txt" to "3b1fbeee59cb47e1e015fe41535218ec9a778444be2dc98d145b91df85b36002"
        )
        private val INSTALL_LOCK = Any()
    }
}
