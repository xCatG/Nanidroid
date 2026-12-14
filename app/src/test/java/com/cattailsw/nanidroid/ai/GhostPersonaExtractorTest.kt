package com.cattailsw.nanidroid.ai

import com.cattailsw.nanidroid.ghost.GHOST_DESCRIPTOR_LIMIT
import com.cattailsw.nanidroid.install.NarArchiveReader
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
                DialogueBeat("sakura", "Hello there! How are you?", surface = 0),
                DialogueBeat("kero", "I am doing fine.", surface = 10)
            ),
            beats
        )
    }

    @Test
    fun parseSakuraScriptToBeats_handlesHAndUTagsAndNameMacros() {
        val raw = "\\h\\s0Welcome, %selfname2!\\_w[500]\\c\\u\\s[10]Hi %keroname!\\e"
        val beats = GhostPersonaExtractor.parseSakuraScriptToBeats(
            script = raw,
            sakuraName = "Alice",
            keroName = "Bob"
        )

        assertEquals(
            listOf(
                DialogueBeat("sakura", "Welcome, Alice!", surface = 0),
                DialogueBeat("kero", "Hi Bob!", surface = 10)
            ),
            beats
        )
    }

    @Test
    fun parseSakuraScriptToBeats_preservesTextAfterUnknownTagsAndEscapes() {
        val raw = "\\0\\xHello\\dWorld\\k[2]Again \\\\0not-kero \\q[a\\]b,Ev] \\![a,b,c]%(expr)\${var}\\eMid"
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
    fun extractFromDirectory_expandsBothSakuraNamesWithDescriptorFallbacks() {
        val master = tempFolder.newFolder("ghost", "master")
        File(master, "content.txt").writeText("""OnTalk,\0I'm %selfname. Call me %selfname2.\e""")
        fun checkNames(fields: String, expected: String) {
            File(master, "descript.txt").writeText(fields)
            val profile = GhostPersonaExtractor.extractFromDirectory(tempFolder.root)
            assertEquals(expected, profile.samples.single().beats.single().text)
        }
        checkNames("sakura.name,Alice\nsakura.name2,Ally", "I'm Alice. Call me Ally.")
        checkNames("sakura.name,Alice", "I'm Alice. Call me Alice.")
        checkNames("sakura.name,Alice\nsakura.name2,   ", "I'm Alice. Call me Alice.")
        checkNames("sakura.name,   ", "I'm Sakura. Call me Sakura.")
        checkNames("name,Test", "I'm Sakura. Call me Sakura.")
        checkNames("sakura.name2,Ally", "I'm Sakura. Call me Ally.")
    }

    @Test
    fun extractFromDirectory_oversizedDescriptorKeepsDialogueAndUsesFallbackNames() {
        val root = createSyntheticGhost("FallbackGhost", "Alice", "Bob", listOf(0, 10))
        File(root, "ghost/master/descript.txt").appendText("x".repeat(GHOST_DESCRIPTOR_LIMIT))
        File(root, "ghost/master/content.txt").writeText("""OnTalk,\0Hello %selfname!\1Hi %keroname!\e""")

        val profile = GhostPersonaExtractor.extractFromDirectory(root)

        assertEquals("FallbackGhost", profile.ghostName)
        assertEquals("Sakura", profile.sakuraName)
        assertEquals("Kero", profile.keroName)
        assertEquals(null, profile.craftman)
        assertEquals(setOf(0, 10), profile.availableSurfaces)
        assertEquals(listOf("Hello Sakura!", "Hi Kero!"), profile.samples.single().beats.map { it.text })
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
        val beats = profile.samples.flatMap { it.beats }
        fun speakerFor(text: String) = beats.single { text in it.text }.speaker
        assertEquals("kero", speakerFor("おはよう"))
        assertEquals("kero", speakerFor("ほんとだな"))
        assertEquals("sakura", speakerFor("散歩でも"))
        assertEquals("sakura", speakerFor("お茶でも"))
        assertEquals("kero", speakerFor("渋いの"))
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
            addEntry("install.txt", "type,ghost\ndirectory,sjis_names\n".toByteArray())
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
            addEntry("ghost/master/satori_savedata.sat", "＊Saved\n：Private saved line.\n".toByteArray())
        }

        val profile = extractFromArchive(nar)
        assertEquals("日本語ゴースト", profile.ghostName)
        assertEquals("桜", profile.sakuraName)
        assertEquals("ケロ", profile.keroName)
        assertEquals(setOf(0), profile.availableSurfaces)
        assertEquals(1, profile.samples.size)
        assertTrue(profile.samples[0].beats[0].text.contains("日本語ファイル名"))
    }

    @Test
    fun extractFromArchive_bundledNanidroidZip() {
        val archive = tempFolder.newFile("nanidroid.zip")
        requireNotNull(javaClass.getResourceAsStream("/nanidroid.zip")).use { input ->
            archive.outputStream().use { output -> input.copyTo(output) }
        }
        val profile = extractFromArchive(archive)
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

    @Test
    fun extractFromDirectory_satoriSurfacesVariablesAndChoices() {
        val directBeats = GhostPersonaExtractor.parseSakuraScriptToBeats(
            script = "（０）おはよう！（５２）えっ、本当？",
            isSatori = true
        )
        assertEquals(
            listOf(DialogueBeat("sakura", "おはよう！えっ、本当？", surface = 0)),
            directBeats
        )
        val splitBeats = GhostPersonaExtractor.parseSakuraScriptToBeats(
            script = "（５２）えっ？\\1（１０）どうした！",
            isSatori = true
        )
        assertEquals(
            listOf(
                DialogueBeat("sakura", "えっ？", surface = 52),
                DialogueBeat("kero", "どうした！", surface = 10)
            ),
            splitBeats
        )
        val nonSatoriBeats = GhostPersonaExtractor.parseSakuraScriptToBeats(
            script = "\\0\\s[0]（２０２６）年の予定（笑）\\e",
            isSatori = false
        )
        assertEquals(
            listOf(DialogueBeat("sakura", "（２０２６）年の予定（笑）", surface = 0)),
            nonSatoriBeats
        )

        val ghostDir = createSyntheticGhost(
            name = "SatoriSurfaceGhost",
            sakura = "さとり",
            kero = "うにゅう",
            surfaces = listOf(0, 10, 52)
        )
        File(ghostDir, "ghost/master/dic_satori.txt").writeText(
            """
            ＊OnBoot
            ：（０）おはよう、今日も頑張ろうね。
            （５２）えっ、もうお昼！？
            ${'\t'}＿選択肢A
            　＿選択肢B
            1：（１０）落ち着けよ。
            ＠単語リスト
            りんご
            みかん

            ＊OnMidColon
            ：こんにちは：はい、こんにちは。

            ＊OnUserVar
            （０）こんにちは、（ユーザ名）さん！
            """.trimIndent(),
            Charsets.UTF_8
        )

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir)
        assertEquals(2, profile.samples.size)
        val joined = profile.samples.flatMap { it.beats }.joinToString(" ") { it.text }
        assertFalse(joined.contains("（０）"))
        assertFalse(joined.contains("（５２）"))
        assertFalse(joined.contains("選択肢"))
        assertFalse(joined.contains("ユーザ名"))
        assertFalse(joined.contains("りんご"))
        assertTrue(joined.contains("おはよう"))
        assertTrue(profile.samples.any { s -> s.beats.size == 2 && s.beats[1].text.contains("はい、こんにちは") })
        assertTrue(profile.sakuraSurfaces.any { it.id == 0 })
    }

    @Test
    fun parseSakuraScriptToBeats_isolatesExtraCharacterSegments() {
        val raw = "\\0\\s[0]Sakura start.\\p[2]\\s[20]Third character line.\\p[3]Fourth character." +
            "\\1\\s[10]Kero reply.\\p[0]Sakura end.\\e"
        val beats = GhostPersonaExtractor.parseSakuraScriptToBeats(raw)

        assertEquals(
            listOf(
                DialogueBeat("sakura", "Sakura start.", surface = 0),
                DialogueBeat("kero", "Kero reply.", surface = 10),
                DialogueBeat("sakura", "Sakura end.", surface = 0)
            ),
            beats
        )
        val joined = beats.joinToString(" ") { it.text }
        assertFalse(joined.contains("Third character"))
        assertFalse(joined.contains("Fourth character"))
    }

    @Test
    fun extractFromDirectory_detectsSoloSakuraGhost() {
        val ghostDir = createSyntheticGhost(
            name = "SoloGhost",
            sakura = "Hana",
            kero = "UnusedKero",
            surfaces = listOf(0, 5)
        )
        File(ghostDir, "ghost/master/content.txt").writeText(
            """
            OnBoot,\0\s[0]\1\s[-1]\0Good morning, it's just me today!\e
            OnTalk,\0\s[5]The breeze feels nice.\e
            """.trimIndent(),
            Charsets.UTF_8
        )

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir)
        assertFalse(profile.hasKero)
        assertTrue(profile.keroSurfaces.isEmpty())
        assertTrue(profile.allowedSurfaces("kero").isEmpty())
        assertEquals(null, profile.defaultSurface("kero"))

        val prefix = profile.toPromptPrefix(maxSamples = 8, maxChars = 1800)
        assertFalse(prefix.contains("- Kero (speaker \"kero\")"))
        assertTrue(prefix.contains("Use ONLY speaker \"sakura\""))
    }

    @Test
    fun extractFromDirectory_parsesSurfaceAliasesAndRanksObservedPalette() {
        val ghostDir = createSyntheticGhost(
            name = "AliasGhost",
            sakura = "Mika",
            kero = "Pochi",
            surfaces = listOf(0, 2, 5, 10, 8000, 8001)
        )
        File(ghostDir, "shell/master/surfaces.txt").writeText(
            """
            sakura.surface.alias
            {
                0,[1,2]
                smile,[5]
                normal,[0]
            }
            kero.surface.alias {
                happy,[10]
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        File(ghostDir, "ghost/master/content.txt").writeText(
            """
            OnTalk1,\0\s[5]Haha, that's hilarious!\1\s[10]Right?\e
            OnTalk2,\0\s[5]Look at this sunny sky!\e
            OnTalk3,\0\s[5]Yay, snack time!\e
            OnTalk4,\0\s[0]Good morning.\e
            OnTalk5,\0\s[0]Time to get started.\e
            OnTalk6,\0\s[2]Hmm, let me think.\e
            OnTalk7,\0\s[999]Unlisted surface should be excluded.\e
            """.trimIndent(),
            Charsets.UTF_8
        )

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir, maxSamples = 8)
        assertTrue(profile.hasKero)
        assertEquals(listOf(5, 0, 2), profile.sakuraSurfaces.map { it.id })
        assertEquals("smile", profile.sakuraSurfaces[0].label)
        assertEquals(3, profile.sakuraSurfaces[0].count)
        assertEquals("normal", profile.sakuraSurfaces[1].label)
        assertEquals(null, profile.sakuraSurfaces[2].label)
        assertTrue(profile.sakuraSurfaces[2].sampleText?.contains("Hmm") == true)
        assertFalse(profile.sakuraSurfaces.any { it.id == 8000 || it.id == 999 })

        assertEquals(setOf(0, 2, 5), profile.allowedSurfaces("sakura"))
        assertEquals(0, profile.defaultSurface("sakura"))
        assertEquals(setOf(10), profile.allowedSurfaces("kero"))
        assertEquals(10, profile.defaultSurface("kero"))

        val fullPrefix = profile.toPromptPrefix(maxSamples = 8, maxChars = 1800)
        assertTrue(
            fullPrefix.contains("- Sakura expressions: 5 (\"smile\"), 0 (\"normal\"), 2 (\"Hmm, let me think.\")")
        )
        assertTrue(fullPrefix.contains("- Kero expressions: 10 (\"happy\")"))

        // Under tight budget, expression palettes drop before rules.
        val tightPrefix = profile.toPromptPrefix(maxSamples = 8, maxChars = 260)
        assertTrue(tightPrefix.length <= 260)
        assertTrue(tightPrefix.contains("## Rules"))
        assertFalse(tightPrefix.contains("- Sakura expressions:"))
    }

    @Test
    fun extractFromDirectory_emptyAvailableSurfacesAndShortKeroReply() {
        val ghostDir = createSyntheticGhost(
            name = "NoImagesShortKero",
            sakura = "Aoi",
            kero = "Ren",
            surfaces = emptyList()
        )
        File(ghostDir, "ghost/master/content.txt").writeText(
            """
            OnShortKero,\1\s[10]はい\e
            OnSakuraTalk,\0\s[8001]Hello world from sakura!\e
            """.trimIndent(),
            Charsets.UTF_8
        )

        val profile = GhostPersonaExtractor.extractFromDirectory(ghostDir)
        assertTrue(profile.hasKero)
        assertTrue(profile.availableSurfaces.isEmpty())
        assertTrue(profile.sakuraSurfaces.isEmpty())
        assertTrue(profile.allowedSurfaces("sakura").isEmpty())
        assertEquals(null, profile.defaultSurface("sakura"))
    }

    private fun extractFromArchive(archive: File): GhostPersonaProfile {
        val reader = NarArchiveReader()
        val root = tempFolder.newFolder()
        reader.extract(archive, reader.inspect(archive), root) {}
        return GhostPersonaExtractor.extractFromDirectory(root)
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
