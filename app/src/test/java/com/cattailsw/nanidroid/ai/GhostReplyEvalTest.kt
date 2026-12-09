package com.cattailsw.nanidroid.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GhostReplyEvalTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val descriptor = "charset,UTF-8\nname,Test Ghost\nsakura.name,Hana\nkero.name,Ren\n"
    private val dialogue = """OnBoot,\0\s[0]Stock greeting.\1\s[10]Stock reaction.\e"""

    @Test
    fun evaluatesArchiveAndDirectoryWithDuoAndRetry() {
        ZipOutputStream(tempFolder.newFile("fixture.nar").outputStream()).use { archive ->
            for ((path, text) in mapOf("descript.txt" to descriptor, "dialogue.txt" to dialogue)) {
                archive.putNextEntry(ZipEntry("ghost/master/$path"))
                archive.write(text.toByteArray())
                archive.closeEntry()
            }
        }
        val ghostDir = tempFolder.newFolder("unpacked")
        writeGhost(ghostDir, dialogue)
        val requests = mutableListOf<JsonObject>()
        val rows = evaluate(
            """
            {"archive":"fixture.nar","sha256":"fixture-id","user":"Hello!"}
            {"ghostDir":"unpacked","speaker":"Ren","maxTokens":80,"user":"Hello!"}
            """.trimIndent()
        ) { request ->
            requests += request
            when (requests.size) {
                1 -> bridgeReply("A: Stock greeting.", 21)
                2 -> bridgeReply("A: Welcome back.\nB: What a surprise.", 17)
                else -> bridgeReply("A: Back already?\nB: Be nice.", 9)
            }
        }
        assertEquals(3, requests.size)
        assertEquals(listOf(96, 96, 80), requests.map { it["max_tokens"].asInt })
        assertTrue(requests.all { it["temperature"].asInt == 0 && !it["enable_thinking"].asBoolean })
        assertTrue(requests.none { it.has("persona_prefix") })
        assertEquals(2, rows.size)
        val archive = rows[0]
        assertEquals("fixture-id", archive["sha256"].asString)
        assertEquals("Test Ghost", archive["ghost"].asString)
        assertEquals("Hana", archive["speaker"].asString)
        assertEquals("Ren", archive["companion"].asString)
        assertEquals("Welcome back.", archive["answer"].asString)
        assertEquals("A: Welcome back.\nB: What a surprise.", archive["rawResponse"].asString)
        val reaction = archive.getAsJsonObject("reaction")
        assertEquals("Ren", reaction["speaker"].asString)
        assertEquals("What a surprise.", reaction["text"].asString)
        assertTrue(archive["allowReaction"].asBoolean)
        assertTrue(archive["retried"].asBoolean)
        assertEquals(0, archive["voiceExampleLimit"].asInt)
        for ((index, role) in listOf("system", "prompt").withIndex()) {
            val message = requests[1].getAsJsonArray("messages")[index].asJsonObject
            assertEquals(archive[role].asString, message["content"].asString)
        }
        assertFalse(archive["prompt"].asString.contains("Stock greeting."))
        assertEquals("gemini-nano", archive["model"].asString)
        assertEquals("Gemini Nano Fast", archive["model_label"].asString)
        assertEquals(4, archive["model_ready_ms"].asInt)
        assertEquals(17, archive["bridge_elapsed_ms"].asInt)
        assertTrue(archive["elapsed_ms"].asLong >= 0)

        val directory = rows[1]
        assertEquals("Test Ghost", directory["ghost"].asString)
        assertEquals("Hana", directory["companion"].asString)
        assertEquals("Back already?", directory["answer"].asString)
        assertEquals("Hana", directory.getAsJsonObject("reaction")["speaker"].asString)
        assertFalse(directory["retried"].asBoolean)
    }

    @Test
    fun usesSoloModeWhenDisabledOrWhenGhostHasNoPartner() {
        writeGhost(tempFolder.newFolder("unpacked"), dialogue)
        writeGhost(tempFolder.newFolder("solo"), """OnBoot,\0Stock greeting.\e""")
        val rows = evaluate(
            """
            {"ghostDir":"unpacked","allowDuo":false,"companion":"Ren","user":"Hello!"}
            {"ghostDir":"solo","allowDuo":true,"companion":"Ren","user":"Hello!"}
            """.trimIndent()
        ) { bridgeReply("Welcome back.", 10) }
        assertEquals(2, rows.size)
        for (row in rows) {
            assertFalse(row["allowReaction"].asBoolean)
            assertFalse(row.has("companion"))
            assertFalse(row.has("reaction"))
            assertEquals("Welcome back.", row["answer"].asString)
        }
    }

    private fun evaluate(jsonl: String, transport: (JsonObject) -> JsonObject): List<JsonObject> {
        val input = tempFolder.newFile("input.jsonl").apply { writeText(jsonl) }
        val output = File(tempFolder.root, "output.jsonl")
        runGhostReplyEval(input, output, transport)
        return output.readLines().map { JsonParser.parseString(it).asJsonObject }
    }

    private fun writeGhost(root: File, lines: String) {
        val master = File(root, "ghost/master").apply { mkdirs() }
        File(master, "descript.txt").writeText(descriptor)
        File(master, "dialogue.txt").writeText(lines)
    }

    private fun bridgeReply(content: String, elapsed: Int): JsonObject = JsonParser.parseString(
        """
        {"choices":[{"message":{}}],"model":"gemini-nano","model_label":"Gemini Nano Fast",
         "model_ready_ms":4,"elapsed_ms":$elapsed}
        """.trimIndent()
    ).asJsonObject.apply {
        getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message").addProperty("content", content)
    }
}
