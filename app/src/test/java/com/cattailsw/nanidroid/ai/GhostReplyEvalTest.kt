package com.cattailsw.nanidroid.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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
        assertTrue(requests.all { it["request_style"].asString == "in_app" })
        assertTrue(requests.none { it.has("persona_prefix") })
        assertEquals(2, rows.size)
        val archive = rows[0]
        assertEquals("fixture-id", archive["sha256"].asString)
        assertEquals("Test Ghost", archive["ghost"].asString)
        assertEquals("Hana", archive["speaker"].asString)
        assertEquals("Ren", archive["companion"].asString)
        assertEquals("A: Stock greeting.", archive["firstRawResponse"].asString)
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
        assertFalse(directory.has("firstRawResponse"))
    }

    @Test
    fun usesSoloModeWhenDisabledOrWhenGhostHasNoPartner() {
        writeGhost(tempFolder.newFolder("unpacked"), dialogue)
        writeGhost(tempFolder.newFolder("solo"), """OnBoot,\0Stock greeting.\e""")
        val rows = evaluate(
            """
            {"ghostDir":"unpacked","allowDuo":false,"companion":"Ren","user":"Hello!"}
            {"ghostDir":"solo","allowDuo":true,"user":"Hello!"}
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

    @Test
    fun recordsQualityFailureAndContinuesToNextRow() {
        writeGhost(tempFolder.newFolder("unpacked"), dialogue)
        val replies = listOf("A: Stock greeting.", "A: Stock greeting.", "A: Welcome back.").iterator()
        val rows = evaluate(
            """
            {"ghostDir":"unpacked","sha256":"quality-case","user":"Hello!"}
            {"ghostDir":"unpacked","user":"Hello again!"}
            """.trimIndent()
        ) { bridgeReply(replies.next(), 12) }

        assertEquals(2, rows.size)
        val failed = rows.first()
        assertEquals("quality-case", failed["sha256"].asString)
        assertTrue(failed["retried"].asBoolean)
        assertEquals("A: Stock greeting.", failed["firstRawResponse"].asString)
        assertEquals("A: Stock greeting.", failed["rawResponse"].asString)
        assertTrue(failed["error"].asString.contains("original reply"))
        assertFalse(failed.has("answer"))
        assertEquals(0, failed["voiceExampleLimit"].asInt)
        assertFalse(failed["prompt"].asString.contains("Stock greeting."))
        assertTrue(failed["system"].asString.contains("brief exchange"))
        assertEquals("Hana", failed["speaker"].asString)
        assertEquals("Ren", failed["companion"].asString)
        assertEquals(12, failed["bridge_elapsed_ms"].asInt)
        assertTrue(failed["elapsed_ms"].asLong >= 0)
        assertEquals("Welcome back.", rows.last()["answer"].asString)
    }

    @Test
    fun rejectsUnknownSpeaker() {
        writeGhost(tempFolder.newFolder("unpacked"), dialogue)
        val failure = assertThrows(IllegalStateException::class.java) {
            evaluate("""{"ghostDir":"unpacked","speaker":"Unknown","user":"Hello!"}""") {
                error("Unexpected transport call")
            }
        }
        assertEquals("Evaluation failed on input line 1", failure.message)
        assertTrue(failure.cause?.message.orEmpty().contains("Unknown speaker"))
    }

    @Test
    fun rejectsInvalidCompanionEvenWhenDuoIsDisabled() {
        writeGhost(tempFolder.newFolder("unpacked"), dialogue)
        val failure = assertThrows(IllegalStateException::class.java) {
            evaluate("""{"ghostDir":"unpacked","companion":"Hana","allowDuo":false,"user":"Hello!"}""") {
                error("Unexpected transport call")
            }
        }
        assertEquals("Evaluation failed on input line 1", failure.message)
        assertTrue(failure.cause?.message.orEmpty().contains("Invalid companion"))
    }

    @Test
    fun splitsCachedPersonaPrefixFromTheUserMessage() {
        writeGhost(tempFolder.newFolder("unpacked"), dialogue)
        val rows = evaluate("""{"ghostDir":"unpacked","cachedPrefix":true,"user":"Hello!"}""") { payload ->
            assertEquals("in_app", payload["request_style"].asString)
            val prefix = payload["persona_prefix"].asString
            assertTrue(prefix.contains("Speaking character: Hana"))
            val userMessage = payload.getAsJsonArray("messages")[1].asJsonObject["content"].asString
            assertFalse(userMessage.contains(prefix))
            assertTrue(userMessage.endsWith("Current user: Hello!"))
            bridgeReply("A: Welcome back.", 10)
        }
        assertTrue(rows.single()["prompt"].asString.contains("Speaking character: Hana"))
    }

    @Test
    fun malformedBridgeResponseAbortsTheBatch() {
        writeGhost(tempFolder.newFolder("unpacked"), dialogue)
        var calls = 0
        val failure = assertThrows(IllegalStateException::class.java) {
            evaluate(
                """
                {"ghostDir":"unpacked","user":"Hello!"}
                {"ghostDir":"unpacked","user":"Hello again!"}
                """.trimIndent()
            ) {
                calls++
                bridgeReply("A: Welcome back.", 10).apply {
                    getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message").remove("content")
                }
            }
        }
        assertEquals(1, calls)
        assertEquals("Evaluation failed on input line 1", failure.message)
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
