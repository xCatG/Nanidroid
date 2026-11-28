package com.cattailsw.nanidroid.ai

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.time.TimeSource

private val gson = Gson()

/** JSONL input and output paths, passed via Gradle's --args. Relative NAR paths use the input's directory. */
fun main(args: Array<String>) {
    require(args.size == 2) { "Usage: evalGhostReplies --args='INPUT.jsonl NEW_OUTPUT.jsonl'" }
    val input = File(args[0]).absoluteFile
    val inputDirectory = requireNotNull(input.parentFile)
    val output = File(args[1])
    input.bufferedReader().use { reader ->
        Files.newBufferedWriter(output.toPath(), StandardOpenOption.CREATE_NEW).use { writer ->
            var lastArchive: File? = null
            var lastProfile: GhostPersonaProfile? = null
            for ((index, line) in reader.lineSequence().withIndex()) {
                if (line.isBlank()) continue
                try {
                    val item = JsonParser.parseString(line).asJsonObject
                    val archive = inputDirectory.resolve(item.text("archive")).canonicalFile
                    val profile = lastProfile?.takeIf { archive == lastArchive }
                        ?: GhostPersonaExtractor.extractFromArchive(archive)
                    lastArchive = archive
                    lastProfile = profile
                    val speaker = item.get("speaker")?.asString ?: profile.sakuraName
                    val history = item.getAsJsonArray("history")?.map { entry ->
                        val turn = entry.asJsonObject
                        GhostReplyTurn(turn.text("user"), turn.text("speaker"), turn.text("reply"))
                    }.orEmpty()
                    val limit = item.get("voiceExampleLimit")?.asInt ?: 2
                    val prompt = profile.buildReplyPrompt(
                        item.text("context"), item.text("user"), speaker, history, limit
                    )
                    val started = TimeSource.Monotonic.markNow()
                    val reply = generateReply(prompt, item.get("cachedPrefix")?.asBoolean == true)
                    val result = JsonObject().apply {
                        item.get("sha256")?.let { add("sha256", it) }
                        addProperty("voiceExampleLimit", limit)
                        addProperty("ghost", profile.ghostName)
                        addProperty("speaker", speaker)
                        addProperty("system", prompt.systemInstruction)
                        addProperty("prompt", prompt.userMessage)
                        addProperty("response", reply)
                        addProperty("elapsed_ms", started.elapsedNow().inWholeMilliseconds)
                    }
                    writer.appendLine(gson.toJson(result))
                    writer.flush()
                } catch (error: Exception) {
                    throw IllegalStateException("Evaluation failed on input line ${index + 1}", error)
                }
            }
        }
    }
}

private fun JsonObject.text(key: String): String = requireNotNull(get(key)) { "Missing field: $key" }.asString

private fun generateReply(prompt: GhostReplyPrompt, cachedPrefix: Boolean): String {
    val user = if (cachedPrefix) prompt.userMessage.removePrefix(prompt.personaPrefix) else prompt.userMessage
    val payload = mutableMapOf(
        "model" to "gemini-nano",
        "temperature" to 0,
        "max_tokens" to 192,
        "messages" to listOf(
            mapOf("role" to "system", "content" to prompt.systemInstruction),
            mapOf("role" to "user", "content" to user)
        )
    )
    if (cachedPrefix) payload["persona_prefix"] = prompt.personaPrefix
    val connection = URI("http://127.0.0.1:18080/v1/chat/completions").toURL().openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "POST"
        connection.connectTimeout = 5_000
        connection.readTimeout = 120_000
        connection.instanceFollowRedirects = false
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(gson.toJson(payload)) }
        check(connection.responseCode == 200) {
            val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            "Nano bridge returned HTTP ${connection.responseCode}: ${detail.orEmpty()}"
        }
        val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { JsonParser.parseReader(it) }
        return body.asJsonObject.getAsJsonArray("choices")[0].asJsonObject
            .getAsJsonObject("message").text("content").also { check(it.isNotBlank()) { "Empty Nano reply" } }
    } finally {
        connection.disconnect()
    }
}
