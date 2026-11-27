package com.cattailsw.nanidroid.ai

import com.cattailsw.nanidroid.engine.BuiltInShiori
import com.cattailsw.nanidroid.ghost.DescriptorReader
import com.cattailsw.nanidroid.ghost.GHOST_DESCRIPTOR_LIMIT
import com.cattailsw.nanidroid.ghost.ShellFiles
import com.cattailsw.nanidroid.ghost.SurfaceFileName
import com.cattailsw.nanidroid.runtime.SakuraScriptText
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.logging.Logger
import org.apache.commons.compress.archivers.zip.ZipFile

/**
 * Pure-Kotlin extractor that builds a [GhostPersonaProfile] from an installed ghost directory
 * or a `.nar`/`.zip` archive without mutating files or loading native SHIORI binaries.
 */
object GhostPersonaExtractor {
    private const val DICTIONARY_BYTE_LIMIT = 2 * 1024 * 1024
    private const val MIN_SAMPLE_CHARS = 4
    private const val MAX_SAMPLE_CHARS = 320

    private val logger = Logger.getLogger(GhostPersonaExtractor::class.java.name)
    private val ALLOWED_DICT_EXTENSIONS = setOf("dic", "txt", "kis", "aya", "sat")
    private val SKIPPED_FILENAMES = setOf(
        "descript.txt",
        "install.txt",
        "alias.txt",
        "surfaces.txt",
        "developer_options.txt",
        "satori_conf.txt",
        "yaya.txt",
        "aya.txt"
    )
    private val SKIPPED_PREFIXES = listOf("readme", "updates", "thumbnail", "savedata")
    private val SKIPPED_SUBDIRS = setOf("profile", "var", "savedata")
    private val SAKURA_MARKERS = listOf("\\0", "\\1", "\\h", "\\u", "\\s[", "\\e")
    private val SAKURA_DIGIT_SURFACE = Regex("""\\s[0-9]""")
    private val SATORI_HEADER_LINE = Regex("""(?m)^\s*[＊*]""")
    private val WHITESPACE = Regex("""\s+""")
    private val HAS_WORD_CHAR = Regex("""[\p{L}\p{N}]""")
    private val SATORI_SPEAKER_PREFIX = Regex("""^([01]?)：(.*)$""")
    private val KAWARI_ENTRY = Regex("""^\s*(?:[A-Za-z0-9_.]+\s*)?[:=]\s*(.+)$""")
    private val MACRO_PATTERN = Regex("""%[A-Za-z0-9_]+(?:\$[A-Za-z])?""")
    private val UNRESOLVED_EXPANSION = Regex("""(\$\{|\$\(|%\()""")
    private val BUILTIN_NON_DIALOGUE_KEYS = setOf(
        "homeurl",
        "OnGhostChanging",
        "OnGhostChanged",
        "OnInstallFailure"
    )

    fun extractFromDirectory(ghostDir: File, maxSamples: Int = 8): GhostPersonaProfile {
        require(ghostDir.isDirectory) { "Ghost directory does not exist: ${ghostDir.path}" }

        val descriptFile = findRelativeFile(ghostDir, "ghost/master/descript.txt")
        val descriptorFields = if (descriptFile != null && descriptFile.isFile) {
            DescriptorReader.read(
                ShellFiles.readAtMost(descriptFile, GHOST_DESCRIPTOR_LIMIT, "Ghost descriptor too large")
            )
        } else {
            emptyMap()
        }

        val surfaces = scanSurfacesFromDirectory(ghostDir)
        val masterDir = findRelativeFile(ghostDir, "ghost/master")
        val dictFiles = if (masterDir != null && masterDir.isDirectory) {
            masterDir.walkTopDown()
                .onEnter { dir -> dir == masterDir || dir.name.lowercase() !in SKIPPED_SUBDIRS }
                .filter { it.isFile && isDictionaryCandidate(it.name) }
                .sortedBy { it.relativeTo(masterDir).path.replace('\\', '/') }
                .mapNotNull { file ->
                    try {
                        file.name to ShellFiles.readAtMost(
                            file,
                            DICTIONARY_BYTE_LIMIT,
                            "Dictionary file exceeds limit: ${file.name}"
                        )
                    } catch (e: IllegalArgumentException) {
                        logger.warning("Skipping oversized dictionary ${file.name}: ${e.message}")
                        null
                    } catch (e: IOException) {
                        logger.warning("Skipping unreadable dictionary ${file.name}: ${e.message}")
                        null
                    }
                }
                .toList()
        } else {
            emptyList()
        }

        return buildProfile(
            fallbackGhostName = ghostDir.name,
            descriptorFields = descriptorFields,
            availableSurfaces = surfaces,
            dictionaryContents = dictFiles,
            maxSamples = maxSamples
        )
    }

    fun extractFromArchive(archiveFile: File, maxSamples: Int = 8): GhostPersonaProfile {
        require(archiveFile.isFile) { "Archive file does not exist: ${archiveFile.path}" }

        ZipFile.builder()
            .setFile(archiveFile)
            .setCharset("windows-31j")
            .setUseUnicodeExtraFields(true)
            .setMaxNumberOfDisks(1)
            .get()
            .use { zip ->
                val entries = zip.entries.asSequence()
                    .filter { !it.isDirectory }
                    .map { entry -> entry to entry.name.replace('\\', '/').trimStart('/') }
                    .toList()

                val rootPrefix = detectArchiveRootPrefix(entries.map { it.second })
                val normalizedEntries = entries.mapNotNull { (entry, path) ->
                    val rel = if (rootPrefix.isNotEmpty() && path.startsWith(rootPrefix)) {
                        path.removePrefix(rootPrefix)
                    } else if (rootPrefix.isEmpty()) {
                        path
                    } else {
                        return@mapNotNull null
                    }
                    entry to rel
                }

                val descriptEntry = normalizedEntries.firstOrNull {
                    it.second.equals("ghost/master/descript.txt", ignoreCase = true)
                }?.first
                val descriptorFields = if (descriptEntry != null) {
                    zip.getInputStream(descriptEntry).use { input ->
                        DescriptorReader.read(
                            ShellFiles.readAtMost(input, GHOST_DESCRIPTOR_LIMIT, "Ghost descriptor too large")
                        )
                    }
                } else {
                    emptyMap()
                }

                val surfaces = scanSurfacesFromArchive(normalizedEntries.map { it.second })
                val dictContents = normalizedEntries
                    .filter { (_, rel) -> isArchiveDictionaryCandidate(rel) }
                    .sortedBy { it.second }
                    .mapNotNull { (entry, rel) ->
                        val fileName = rel.substringAfterLast('/')
                        try {
                            zip.getInputStream(entry).use { input ->
                                fileName to ShellFiles.readAtMost(
                                    input,
                                    DICTIONARY_BYTE_LIMIT,
                                    "Dictionary entry exceeds limit: $rel"
                                )
                            }
                        } catch (e: IllegalArgumentException) {
                            logger.warning("Skipping oversized archive dictionary $rel: ${e.message}")
                            null
                        } catch (e: IOException) {
                            logger.warning("Skipping unreadable archive dictionary $rel: ${e.message}")
                            null
                        }
                    }

                return buildProfile(
                    fallbackGhostName = archiveFile.nameWithoutExtension,
                    descriptorFields = descriptorFields,
                    availableSurfaces = surfaces,
                    dictionaryContents = dictContents,
                    maxSamples = maxSamples
                )
            }
    }

    private fun buildProfile(
        fallbackGhostName: String,
        descriptorFields: Map<String, String>,
        availableSurfaces: Set<Int>,
        dictionaryContents: List<Pair<String, ByteArray>>,
        maxSamples: Int
    ): GhostPersonaProfile {
        val ghostName = descriptorFields["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackGhostName
        val sakuraName = descriptorFields["sakura.name"]?.trim()?.takeIf { it.isNotEmpty() } ?: "Sakura"
        val keroName = descriptorFields["kero.name"]?.trim()?.takeIf { it.isNotEmpty() } ?: "Kero"
        val craftman = (
            descriptorFields["craftmanw"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: descriptorFields["craftman"]?.trim()?.takeIf { it.isNotEmpty() }
            )

        val rawSamples = mutableListOf<DialogueSample>()
        for ((fileName, bytes) in dictionaryContents) {
            val text = decodeDictionaryBytes(bytes)
            val scripts = extractCandidateScripts(fileName, text)
            for (script in scripts) {
                val beats = parseSakuraScriptToBeats(script, sakuraName, keroName)
                if (isUsableSample(beats)) {
                    rawSamples += DialogueSample(beats)
                }
            }
        }

        val curated = selectDiverseSamples(deduplicateSamples(rawSamples), maxSamples)
        return GhostPersonaProfile(
            ghostName = ghostName,
            sakuraName = sakuraName,
            keroName = keroName,
            craftman = craftman,
            availableSurfaces = availableSurfaces,
            samples = curated
        )
    }

    internal fun decodeDictionaryBytes(bytes: ByteArray): String {
        val hasUtf8Bom = bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        val data = if (hasUtf8Bom) bytes.copyOfRange(3, bytes.size) else bytes
        if (hasUtf8Bom) return String(data, Charsets.UTF_8)

        val head = String(data, 0, minOf(data.size, 512), Charsets.ISO_8859_1)
        val declared = head.split(Regex("\r\n|\n")).take(5).firstNotNullOfOrNull { line ->
            val trimmed = line.trim().removePrefix("//").removePrefix("#").trim()
            if (trimmed.startsWith("charset,", ignoreCase = true)) {
                trimmed.substringAfter(',').trim()
            } else {
                null
            }
        }
        if (declared != null) {
            val charset = runCatching { Charset.forName(declared) }.getOrNull()
            if (charset != null) return String(data, charset)
        }

        val strictUtf8 = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            strictUtf8.decode(ByteBuffer.wrap(data)).toString()
        } catch (_: Exception) {
            String(data, Charset.forName("windows-31j"))
        }
    }

    internal fun extractCandidateScripts(fileName: String, content: String): List<String> {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val isSatori = ext == "sat" || SATORI_HEADER_LINE.containsMatchIn(content)
        if (isSatori) {
            return extractSatoriScripts(content)
        }

        val results = mutableListOf<String>()
        if (ext == "txt") {
            val csvScripts = BuiltInShiori.dictionaryEntries(content)
                .filterKeys { it !in BUILTIN_NON_DIALOGUE_KEYS }
                .values
                .filter { containsSakuraMarker(it) }
            if (csvScripts.isNotEmpty()) {
                results += csvScripts
            }
        }

        if (ext == "dic" || ext == "aya" || '{' in content) {
            val yayaScripts = extractYayaScripts(content)
            if (yayaScripts.isNotEmpty()) {
                results += yayaScripts
            }
        }

        if (ext == "kis" || ':' in content || '=' in content) {
            val kawariScripts = extractKawariScripts(content)
            if (kawariScripts.isNotEmpty()) {
                results += kawariScripts
            }
        }

        return results
    }

    private fun extractSatoriScripts(content: String): List<String> {
        val scripts = mutableListOf<String>()
        var inBlock = false
        var currentSpeaker = 0
        val block = StringBuilder()

        fun flushBlock() {
            val built = block.toString().trim()
            if (built.isNotEmpty() && (containsSakuraMarker(built) || built.contains("："))) {
                scripts += built
            }
            block.clear()
            currentSpeaker = 0
        }

        for (rawLine in content.split(Regex("\r\n|\n"))) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("＃") || trimmed.startsWith("#") || trimmed.startsWith("//")) continue
            if (trimmed.startsWith("＊") || (trimmed.startsWith("*") && !trimmed.startsWith("*/"))) {
                flushBlock()
                inBlock = true
                continue
            }
            if (!inBlock) continue
            if (trimmed.isEmpty()) {
                if (block.isNotEmpty()) {
                    flushBlock()
                }
                continue
            }
            if (trimmed.startsWith("＄") || trimmed.startsWith("＠") || trimmed.startsWith("＞")) {
                continue
            }

            val colonMatch = SATORI_SPEAKER_PREFIX.matchEntire(trimmed)
            if (colonMatch != null) {
                val explicit = colonMatch.groupValues[1]
                val body = colonMatch.groupValues[2].trim()
                val nextSpeaker = when (explicit) {
                    "0" -> 0
                    "1" -> 1
                    else -> if (block.isEmpty()) 0 else 1 - currentSpeaker
                }
                currentSpeaker = nextSpeaker
                if (body.isNotEmpty()) {
                    block.append(if (nextSpeaker == 0) "\\0" else "\\1").append(body).append(' ')
                }
            } else {
                if (block.isEmpty() && !containsSakuraMarker(trimmed)) {
                    block.append("\\0")
                }
                block.append(trimmed).append(' ')
            }
        }
        flushBlock()
        return scripts
    }

    private fun extractYayaScripts(content: String): List<String> {
        val scripts = mutableListOf<String>()
        val length = content.length
        val pendingGroup = StringBuilder()
        var braceDepth = 0

        fun flushGroup() {
            val joined = pendingGroup.toString()
            pendingGroup.clear()
            if (joined.isNotEmpty() && containsSakuraMarker(joined)) {
                scripts += joined
            }
        }

        var i = 0
        while (i < length) {
            val c = content[i]
            if (c == '/' && i + 1 < length) {
                if (content[i + 1] == '/') {
                    i += 2
                    while (i < length && content[i] != '\n') i++
                    continue
                }
                if (content[i + 1] == '*') {
                    i += 2
                    while (i + 1 < length && !(content[i] == '*' && content[i + 1] == '/')) i++
                    i += 2
                    continue
                }
            }
            if (c == '{') {
                flushGroup()
                braceDepth++
                i++
                continue
            }
            if (c == '}') {
                flushGroup()
                if (braceDepth > 0) braceDepth--
                i++
                continue
            }
            if (c == '"' || (c == '\'' && (i == 0 || !content[i - 1].isLetterOrDigit()))) {
                val quote = c
                i++
                val literal = StringBuilder()
                var closed = false
                while (i < length) {
                    val ch = content[i]
                    if (ch == quote) {
                        closed = true
                        i++
                        break
                    }
                    if (ch == '\\' && i + 1 < length && content[i + 1] == quote) {
                        literal.append(quote)
                        i += 2
                        continue
                    }
                    if (ch == '\n' || ch == '\r') break
                    literal.append(ch)
                    i++
                }
                val candidate = literal.toString()
                if (closed && candidate.isNotEmpty()) {
                    if (braceDepth > 0) {
                        pendingGroup.append(candidate)
                    } else if (containsSakuraMarker(candidate)) {
                        scripts += candidate
                    }
                } else {
                    flushGroup()
                }
                continue
            }
            if (!c.isWhitespace()) {
                flushGroup()
            }
            i++
        }
        flushGroup()
        return scripts
    }

    private fun extractKawariScripts(content: String): List<String> {
        val scripts = mutableListOf<String>()
        for (rawLine in content.split(Regex("\r\n|\n"))) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith("//")) continue
            val match = KAWARI_ENTRY.matchEntire(trimmed) ?: continue
            val rhs = match.groupValues[1].trim()
            if (containsSakuraMarker(rhs)) {
                scripts += rhs
            }
        }
        return scripts
    }

    internal fun parseSakuraScriptToBeats(
        script: String,
        sakuraName: String = "",
        keroName: String = ""
    ): List<DialogueBeat> {
        val beats = mutableListOf<DialogueBeat>()
        var speaker = "sakura"
        val current = StringBuilder()

        fun flushBeat() {
            val cleaned = current.toString().replace(WHITESPACE, " ").trim()
            current.clear()
            if (cleaned.isEmpty()) return
            val last = beats.lastOrNull()
            if (last != null && last.speaker == speaker) {
                beats[beats.lastIndex] = last.copy(text = "${last.text} $cleaned".replace(WHITESPACE, " ").trim())
            } else {
                beats += DialogueBeat(speaker, cleaned)
            }
        }

        var i = 0
        val len = script.length
        while (i < len) {
            if (SakuraScriptText.isEscape(script, i)) {
                current.append(script[i + 1])
                i += 2
                continue
            }
            val ch = script[i]
            if (ch == '$' && i + 1 < len && (script[i + 1] == '{' || script[i + 1] == '(')) {
                val close = if (script[i + 1] == '{') '}' else ')'
                i = skipBalanced(script, i + 2, script[i + 1], close)
                continue
            }
            if (ch == '%') {
                if (i + 1 < len && (script[i + 1] == '(' || script[i + 1] == '[')) {
                    val close = if (script[i + 1] == '(') ')' else ']'
                    i = skipBalanced(script, i + 2, script[i + 1], close)
                    continue
                }
                val replaced = when {
                    script.startsWith("%selfname2", i) -> {
                        i += "%selfname2".length
                        sakuraName
                    }
                    script.startsWith("%selfname", i) -> {
                        i += "%selfname".length
                        sakuraName
                    }
                    script.startsWith("%keroname", i) -> {
                        i += "%keroname".length
                        keroName
                    }
                    else -> {
                        val macroMatch = MACRO_PATTERN.find(script, i)
                        if (macroMatch != null && macroMatch.range.first == i) {
                            i = macroMatch.range.last + 1
                            ""
                        } else {
                            i++
                            "%"
                        }
                    }
                }
                if (replaced.isNotEmpty()) current.append(replaced)
                continue
            }
            if (ch != '\\') {
                current.append(ch)
                i++
                continue
            }

            i++ // consume '\'
            if (i >= len) break
            val tag = script[i++]
            when (tag) {
                '0', 'h' -> {
                    if (speaker != "sakura") {
                        flushBeat()
                        speaker = "sakura"
                    }
                }
                '1', 'u' -> {
                    if (speaker != "kero") {
                        flushBeat()
                        speaker = "kero"
                    }
                }
                'n' -> {
                    i = skipBracketArgumentIfPresent(script, i)
                    current.append(' ')
                }
                '_' -> {
                    if (i < len) {
                        val sub = script[i++]
                        when (sub) {
                            'n' -> current.append(' ')
                            'q', 's', 'V' -> Unit
                            else -> i = skipBracketArgumentIfPresent(script, i)
                        }
                    }
                }
                's', 'i', 'w', 'b' -> {
                    if (i < len && script[i] == '[') {
                        i = skipBracketArgumentIfPresent(script, i)
                    } else if (i < len && script[i].isDigit()) {
                        i++
                    }
                }
                'q', '!' -> {
                    i = skipBracketArgumentIfPresent(script, i)
                }
                'c', 'e', '-', '4', '5', '6', 'v' -> Unit
                else -> {
                    i = skipBracketArgumentIfPresent(script, i)
                }
            }
        }
        flushBeat()
        return beats
    }

    private fun skipBalanced(script: String, start: Int, open: Char, close: Char): Int {
        var depth = 1
        var i = start
        while (i < script.length && depth > 0) {
            val ch = script[i]
            if (ch == open) depth++ else if (ch == close) depth--
            i++
        }
        return i
    }

    private fun skipBracketArgumentIfPresent(script: String, start: Int): Int {
        if (start >= script.length || script[start] != '[') return start
        var i = start + 1
        while (i < script.length && script[i] != ']') {
            i += if (SakuraScriptText.isEscape(script, i)) 2 else 1
        }
        return if (i < script.length) i + 1 else script.length
    }

    private fun containsSakuraMarker(text: String): Boolean =
        SAKURA_MARKERS.any { it in text } || SAKURA_DIGIT_SURFACE.containsMatchIn(text)

    private fun isUsableSample(beats: List<DialogueBeat>): Boolean {
        if (beats.isEmpty()) return false
        val totalChars = beats.sumOf { it.text.length }
        if (totalChars < MIN_SAMPLE_CHARS || totalChars > MAX_SAMPLE_CHARS) return false
        return beats.all {
            HAS_WORD_CHAR.containsMatchIn(it.text) && !UNRESOLVED_EXPANSION.containsMatchIn(it.text)
        }
    }

    private fun deduplicateSamples(samples: List<DialogueSample>): List<DialogueSample> {
        val seen = HashSet<String>()
        return samples.filter { sample ->
            val key = sample.beats.joinToString("\n") { "${it.speaker}:${it.text}" }
            seen.add(key)
        }
    }

    internal fun selectDiverseSamples(samples: List<DialogueSample>, maxSamples: Int): List<DialogueSample> {
        if (maxSamples <= 0 || samples.isEmpty()) return emptyList()
        if (samples.size <= maxSamples) return samples

        val multiBeat = samples.filter { sample -> sample.beats.map { it.speaker }.distinct().size > 1 }
        val singleBeat = samples.filter { sample -> sample.beats.map { it.speaker }.distinct().size <= 1 }

        val selected = mutableListOf<DialogueSample>()
        val targetMulti = minOf(multiBeat.size, (maxSamples + 1) / 2)
        selected += pickSpread(multiBeat, targetMulti)
        val remaining = maxSamples - selected.size
        selected += pickSpread(singleBeat, remaining)

        if (selected.size < maxSamples) {
            val used = selected.toSet()
            for (sample in samples) {
                if (selected.size >= maxSamples) break
                if (sample !in used) selected += sample
            }
        }
        return selected
    }

    private fun pickSpread(items: List<DialogueSample>, count: Int): List<DialogueSample> {
        if (count <= 0 || items.isEmpty()) return emptyList()
        if (items.size <= count) return items
        if (count == 1) return listOf(items.first())
        val step = (items.size - 1).toDouble() / (count - 1).toDouble()
        return (0 until count).map { idx -> items[(idx * step).toInt().coerceIn(0, items.lastIndex)] }.distinct()
    }

    private fun isArchiveDictionaryCandidate(relPath: String): Boolean {
        val lower = relPath.lowercase()
        if (!lower.startsWith("ghost/master/")) return false
        val subPath = lower.removePrefix("ghost/master/")
        val segments = subPath.split('/')
        if (segments.dropLast(1).any { it in SKIPPED_SUBDIRS }) return false
        return isDictionaryCandidate(segments.last())
    }

    private fun isDictionaryCandidate(fileName: String): Boolean {
        val lower = fileName.lowercase()
        if (lower in SKIPPED_FILENAMES) return false
        if (SKIPPED_PREFIXES.any { lower.startsWith(it) }) return false
        if (lower.endsWith("_savedata.txt")) return false
        val ext = lower.substringAfterLast('.', "")
        return ext in ALLOWED_DICT_EXTENSIONS
    }

    private fun findRelativeFile(root: File, relativePath: String): File? {
        var current = root
        for (segment in relativePath.split('/')) {
            val children = current.listFiles().orEmpty()
            current = children.firstOrNull { it.name.equals(segment, ignoreCase = true) } ?: return null
        }
        return current
    }

    private fun scanSurfacesFromDirectory(ghostDir: File): Set<Int> {
        val shellDir = findRelativeFile(ghostDir, "shell/master")
            ?: findRelativeFile(ghostDir, "shell")?.listFiles()?.firstOrNull { it.isDirectory }
            ?: return emptySet()
        return shellDir.listFiles().orEmpty()
            .filter { it.isFile }
            .mapNotNull { SurfaceFileName.id(it.name) }
            .toSortedSet()
    }

    private fun scanSurfacesFromArchive(relativePaths: List<String>): Set<Int> {
        val masterSurfaces = relativePaths.mapNotNull { path ->
            val lower = path.lowercase()
            if (lower.startsWith("shell/master/") && '/' !in path.removePrefix("shell/master/")) {
                SurfaceFileName.id(path.substringAfterLast('/'))
            } else {
                null
            }
        }.toSortedSet()
        if (masterSurfaces.isNotEmpty()) return masterSurfaces

        return relativePaths.mapNotNull { path ->
            val lower = path.lowercase()
            if (lower.startsWith("shell/")) {
                SurfaceFileName.id(path.substringAfterLast('/'))
            } else {
                null
            }
        }.toSortedSet()
    }

    private fun detectArchiveRootPrefix(paths: List<String>): String {
        if (paths.any { it.equals("ghost/master/descript.txt", ignoreCase = true) }) return ""
        val nested = paths.firstOrNull { it.lowercase().endsWith("/ghost/master/descript.txt") }
        return if (nested != null) {
            nested.substringBefore("ghost/master/", "")
        } else {
            ""
        }
    }
}
