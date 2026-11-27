package com.cattailsw.nanidroid.ai

import java.io.File
import java.nio.charset.Charset
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GhostPersonaExtractorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseSakuraScriptToBeats_stripsTagsAndTracksSpeakers() {
        val raw = "\\0\\s[0]Hello there!\\w9\\nHow are you?\\1\\s[10]\\![open,inputbox,x]" +
            "I am doing fine.\\n\\q[Ask more,OnAskMore]\\e"
        val beats = GhostPersonaExtractor.parseSakuraScriptToBeats(raw)

        assertEquals(
            listOf(
                DialogueBeat("sakura", "Hello there! How are you?"),
                DialogueBeat("kero", "I am doing fine.")
            ),
            beats
        )
    }

    @Test
    fun parseSakuraScriptToBeats_handlesHAndUTagsAndNameMacros() {
        val raw = "\\h\\s0Welcome, %selfname!\\_w[500]\\c\\u\\s[10]Hi %keroname!\\e"
        val beats = GhostPersonaExtractor.parseSakuraScriptToBeats(
            script = raw,
            sakuraName = "Alice",
            keroName = "Bob"
        )

        assertEquals(
            listOf(
                DialogueBeat("sakura", "Welcome, Alice!"),
                DialogueBeat("kero", "Hi Bob!")
            ),
            beats
        )
    }

    @Test
    fun parseSakuraScriptToBeats_preservesTextAfterUnknownTagsAndEscapes() {
        val raw = "\\0\\xHello\\dWorld\\p[2]Again \\\\0not-kero \\q[a\\]b,Ev] \\![a,b,c]%(expr)\${var}\\eMid"
        val beats = GhostPersonaExtractor.parseSakuraScriptToBeats(raw)

        assertEquals(
            listOf(DialogueBeat("sakura", "HelloWorldAgain \\0not-kero Mid")),
            beats
        )
    }

    @Test
    fun parseSakuraScriptToBeats_handlesTrailingBackslashAndEmptyResult() {
        val trailing = "\\0Hello\\"
        assertEquals(listOf(DialogueBeat("sakura", "Hello")), GhostPersonaExtractor.parseSakuraScriptToBeats(trailing))

        val menuOnly = "\\0\\s[0]\\n\\q[Option A,OnA]\\n\\q[Option B,OnB]\\e"
        val commandOnly = "\\0\\s[0]\\w9\\![raise,OnSomething]\\e"

        assertTrue(GhostPersonaExtractor.parseSakuraScriptToBeats(menuOnly).isEmpty())
        assertTrue(GhostPersonaExtractor.parseSakuraScriptToBeats(commandOnly).isEmpty())
    }

    @Test
    fun decodeDictionaryBytes_handlesBomDeclaredAndShiftJis() {
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "こんにちは".toByteArray(Charsets.UTF_8)
        assertEquals("こんにちは", GhostPersonaExtractor.decodeDictionaryBytes(bomBytes))

        val sjisText = "charset,Shift_JIS\n＊OnBoot\n：おはよう"
        val sjisBytes = sjisText.toByteArray(Charset.forName("windows-31j"))
        assertEquals(sjisText, GhostPersonaExtractor.decodeDictionaryBytes(sjisBytes))

        val undeclaredSjis = "＊OnTalk\n：お茶でも飲もうか。"
        assertEquals(
            undeclaredSjis,
            GhostPersonaExtractor.decodeDictionaryBytes(undeclaredSjis.toByteArray(Charset.forName("windows-31j")))
        )
    }

    @Test
    fun extractFromDirectory_builtInCsv() {
        val ghostDir = createSyntheticGhost(
            name = "CsvGhost",
            sakura = "SakuraCsv",
            kero = "KeroCsv",
            surfaces = listOf(0, 10, 25)
        )
        File(ghostDir, "ghost/master/content.txt").writeText(
            """
            ; comment
            OnBoot,\0\s[0]Good morning!\1\s[10]Ready when you are.\e
            OnMenu,\0\s[0]\q[Settings,OnSettings]\e
            OnTalk,\0\s[0]Let's check the weather today.\e
            """.trimIndent(),
            Charsets.UTF_8
        )

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir)
        assertEquals("CsvGhost", profile.ghostName)
        assertEquals("SakuraCsv", profile.sakuraName)
        assertEquals("KeroCsv", profile.keroName)
        assertEquals(setOf(0, 10, 25), profile.availableSurfaces)
        assertEquals(2, profile.samples.size)
        assertTrue(
            profile.samples.any { sample ->
                sample.beats.size == 2 &&
                    sample.beats[0].speaker == "sakura" &&
                    sample.beats[1].speaker == "kero"
            }
        )
    }

    @Test
    fun extractFromDirectory_satoriUtf8ShiftJisAndExplicitSpeakers() {
        val ghostDir = createSyntheticGhost(
            name = "SatoriGhost",
            sakura = "さとり",
            kero = "うにゅう",
            surfaces = listOf(0, 10)
        )
        val utf8Dict = """
            ＊OnBoot
            おはよう、今日もいい天気だね。
            1：ほんとだな。
            0：散歩でも行く？
        """.trimIndent()
        File(ghostDir, "ghost/master/dic01_utf8.txt").writeText(utf8Dict, Charsets.UTF_8)

        val sjisDict = """
            ＊OnTalk
            ：お茶でも飲もうか。
            ：渋いのがいいな。
        """.trimIndent()
        File(ghostDir, "ghost/master/dic02_sjis.txt").writeBytes(
            sjisDict.toByteArray(Charset.forName("windows-31j"))
        )

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir)
        assertEquals(2, profile.samples.size)
        val firstBeats = profile.samples[0].beats
        assertEquals("sakura", firstBeats[0].speaker)
        assertEquals("kero", firstBeats[1].speaker)
        assertEquals("sakura", firstBeats[2].speaker)
        val joined = profile.samples.flatMap { it.beats }.joinToString(" ") { it.text }
        assertTrue(joined.contains("おはよう"))
        assertTrue(joined.contains("お茶でも飲もうか"))
    }

    @Test
    fun extractFromDirectory_yayaMultiLineAndKawari() {
        val ghostDir = createSyntheticGhost(
            name = "MultiEngine",
            sakura = "YayaChan",
            kero = "KawariKun",
            surfaces = listOf(0, 1, 10)
        )
        File(ghostDir, "ghost/master/yaya_talk.dic").writeText(
            """
            // YAYA comment
            OnBoot {
                "\0\s[0]System online."
                "\1\s[10]All sensors nominal.\e"
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        File(ghostDir, "ghost/master/kawari_talk.kis").writeText(
            """
            # Kawari comment
            sentence : \0\s[1]Coffee break time!\1\s[10]Count me in.\e
            """.trimIndent(),
            Charsets.UTF_8
        )

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir)
        assertEquals(2, profile.samples.size)
        val yayaBeats = profile.samples.first { it.beats.any { b -> b.text.contains("System online.") } }.beats
        assertEquals(2, yayaBeats.size)
        assertEquals("kero", yayaBeats[1].speaker)
        assertTrue(profile.samples.flatMap { it.beats }.any { it.text.contains("Coffee break time!") })
    }

    @Test
    fun extractFromDirectory_deduplicatesSelectsDiverseAndRespectsMaxChars() {
        val ghostDir = createSyntheticGhost(
            name = "BudgetGhost",
            sakura = "Alpha",
            kero = "Beta",
            surfaces = listOf(0, 1, 2, 10)
        )
        val lines = buildString {
            repeat(5) {
                appendLine("OnDup$it,\\0\\s[0]This exact line is duplicated.\\e")
            }
            for (i in 1..15) {
                appendLine(
                    "OnUnique$i,\\0\\s[0]Unique conversation number $i with plenty of words." +
                        "\\1\\s[10]Reply number $i from partner.\\e"
                )
            }
        }
        File(ghostDir, "ghost/master/content.txt").writeText(lines, Charsets.UTF_8)

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir, maxSamples = 8)
        assertEquals(8, profile.samples.size)
        val dupCount = profile.samples.count { sample ->
            sample.beats.any { it.text == "This exact line is duplicated." }
        }
        assertEquals(1, dupCount)

        assertEquals("", profile.toPromptPrefix(maxSamples = 8, maxChars = 0))
        val tiny = profile.toPromptPrefix(maxSamples = 8, maxChars = 40)
        assertTrue(tiny.length <= 40)

        val midBudget = profile.toPromptPrefix(maxSamples = 8, maxChars = 450)
        assertTrue(midBudget.length <= 450)
        assertTrue(midBudget.contains("## Character Profile"))
        assertTrue(midBudget.contains("## Rules"))
        assertTrue(midBudget.contains("- Avoid repeating recent lines"))
        assertTrue(midBudget.contains("0-2, 10"))
    }

    @Test
    fun extractFromArchive_shiftJisEntryNames() {
        val nar = tempFolder.newFile("sjis_names.nar")
        ZipArchiveOutputStream(nar).use { zos ->
            zos.encoding = "windows-31j"
            fun addEntry(name: String, bytes: ByteArray) {
                val entry = ZipArchiveEntry(name)
                zos.putArchiveEntry(entry)
                zos.write(bytes)
                zos.closeArchiveEntry()
            }
            addEntry(
                "ghost/master/descript.txt",
                "charset,Shift_JIS\nname,日本語ゴースト\nsakura.name,桜\nkero.name,ケロ\n".toByteArray(
                    Charset.forName("windows-31j")
                )
            )
            addEntry(
                "ghost/master/辞書.txt",
                "＊OnBoot\n：日本語ファイル名のテストだよ。\n：動いてるな！\n".toByteArray(
                    Charset.forName("windows-31j")
                )
            )
            addEntry("shell/master/surface0000.png", byteArrayOf(0))
        }

        val profile = GhostPersonaExtractor.extractFromArchive(nar)
        assertEquals("日本語ゴースト", profile.ghostName)
        assertEquals("桜", profile.sakuraName)
        assertEquals("ケロ", profile.keroName)
        assertEquals(setOf(0), profile.availableSurfaces)
        assertEquals(1, profile.samples.size)
        assertTrue(profile.samples[0].beats[0].text.contains("日本語ファイル名"))
    }

    @Test
    fun extractFromArchive_bundledNanidroidZip() {
        val candidates = listOf(
            File("src/main/assets/nanidroid.zip"),
            File("app/src/main/assets/nanidroid.zip")
        )
        val archive = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate bundled nanidroid.zip from ${File(".").absolutePath}")

        val profile = GhostPersonaExtractor.extractFromArchive(archive, maxSamples = 8)
        assertEquals("Nanidroid", profile.ghostName)
        assertEquals("郭嘉榆", profile.sakuraName)
        assertEquals("ドロイド君", profile.keroName)
        assertEquals("CatTail Software", profile.craftman)
        assertTrue(profile.availableSurfaces.containsAll(setOf(0, 10)))
        assertTrue(profile.samples.isNotEmpty())
        val leftoverTag = Regex("""\\[A-Za-z0-9_!]""")
        assertTrue(
            profile.samples.all { sample ->
                sample.beats.isNotEmpty() && sample.beats.all { beat ->
                    beat.speaker in setOf("sakura", "kero") &&
                        beat.text.isNotBlank() &&
                        !leftoverTag.containsMatchIn(beat.text) &&
                        !beat.text.contains('%')
                }
            }
        )

        val prefix = profile.toPromptPrefix(maxSamples = 8, maxChars = 1800)
        assertTrue(prefix.length <= 1800)
        assertTrue(prefix.contains("## Character Profile"))
        assertTrue(prefix.contains("## Speech Examples"))
        assertTrue(prefix.contains("## Rules"))
        assertFalse(prefix.contains("\\q["))
    }

    private fun createSyntheticGhost(
        name: String,
        sakura: String,
        kero: String,
        surfaces: List<Int>
    ): File {
        val root = tempFolder.newFolder(name)
        val master = File(root, "ghost/master").apply { mkdirs() }
        File(master, "descript.txt").writeText(
            """
            charset,UTF-8
            name,$name
            sakura.name,$sakura
            kero.name,$kero
            craftman,TestAuthor
            """.trimIndent(),
            Charsets.UTF_8
        )
        val shell = File(root, "shell/master").apply { mkdirs() }
        for (id in surfaces) {
            File(shell, "surface%04d.png".format(id)).writeBytes(byteArrayOf(0))
        }
        return root
    }
}
