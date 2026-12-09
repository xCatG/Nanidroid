package com.cattailsw.nanidroid.ai

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

private val gson = Gson()
private const val NANO_MODEL_ID = "gemini-nano"

/** Relative fixture paths use the input JSONL file's directory. */
fun main(args: Array<String>) {
    require(args.size == 2) { "Usage: evalGhostReplies --args='INPUT.jsonl NEW_OUTPUT.jsonl'" }
    runGhostReplyEval(File(args[0]), File(args[1]), ::callBridge)
}

internal fun runGhostReplyEval(input: File, output: File, transport: (JsonObject) -> JsonObject) = runBlocking {
    val inputDirectory = requireNotNull(input.absoluteFile.parentFile)
    input.bufferedReader().use { reader ->
        Files.newBufferedWriter(output.toPath(), StandardOpenOption.CREATE_NEW).use { writer ->
            var lastSource: Pair<File, Boolean>? = null
            var lastProfile: GhostPersonaProfile? = null
            for ((index, line) in reader.lineSequence().withIndex()) {
                if (line.isBlank()) continue
                try {
                    val item = JsonParser.parseString(line).asJsonObject
                    val archive = item.get("archive")?.asString
                    val directory = item.get("ghostDir")?.asString
                    require((archive == null) != (directory == null)) { "Specify exactly one of archive or ghostDir" }
                    val path = inputDirectory.resolve(archive ?: checkNotNull(directory)).canonicalFile
                    val source = path to (archive != null)
                    val profile = lastProfile?.takeIf { lastSource == source } ?: if (archive != null) {
                        GhostPersonaExtractor.extractFromArchive(path)
                    } else {
                        GhostPersonaExtractor.extractFromDirectory(path)
                    }
                    lastSource = source
                    lastProfile = profile
                    writer.appendLine(gson.toJson(evaluateReply(item, profile, transport)))
                    writer.flush()
                } catch (error: Exception) {
                    throw IllegalStateException("Evaluation failed on input line ${index + 1}", error)
                }
            }
        }
    }
}

private suspend fun evaluateReply(
    item: JsonObject,
    profile: GhostPersonaProfile,
    transport: (JsonObject) -> JsonObject
): JsonObject {
    val speaker = item.get("speaker")?.asString ?: profile.sakuraName
    require(speaker == profile.sakuraName || (profile.hasKero && speaker == profile.keroName)) {
        "Unknown speaker: $speaker"
    }
    val other = if (speaker == profile.sakuraName) profile.keroName else profile.sakuraName
    val availableCompanion = other.takeIf { profile.hasKero && it.isNotBlank() && it != speaker }
    item.get("companion")?.asString?.let { requested ->
        require(requested == availableCompanion) { "Invalid companion for $speaker: $requested" }
    }
    val companion = availableCompanion.takeIf { item.get("allowDuo")?.asBoolean != false }
    val history = item.getAsJsonArray("history")?.map { entry ->
        val turn = entry.asJsonObject
        val reaction = turn.getAsJsonObject("reaction")?.let { SpokenReaction(it.text("speaker"), it.text("text")) }
        GhostReplyTurn(turn.text("user"), turn.text("speaker"), turn.text("reply"), reaction)
    }.orEmpty()
    val started = TimeSource.Monotonic.markNow()
    var response: JsonObject? = null
    val result = JsonObject().apply {
        item.get("sha256")?.let { add("sha256", it) }
        addProperty("ghost", profile.ghostName)
        addProperty("speaker", speaker)
        companion?.let { addProperty("companion", it) }
        addProperty("allowReaction", companion != null)
    }
    try {
        val generation = profile.generateReply(
            user = item.text("user"),
            speaker = speaker,
            companion = companion,
            history = history,
            context = item.get("context")?.asString ?: DEFAULT_GHOST_REPLY_CONTEXT,
            maxOutputTokens = item.get("maxTokens")?.asInt ?: DEFAULT_GHOST_REPLY_TOKENS,
            voiceExampleLimit = item.get("voiceExampleLimit")?.asInt ?: DEFAULT_GHOST_VOICE_EXAMPLES
        ) { prompt, tokens ->
            val reply = transport(bridgePayload(prompt, tokens, item.get("cachedPrefix")?.asBoolean == true))
            response = reply
            reply.getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message").text("content")
        }
        result.recordAttempt(
            generation.prompt, generation.rawReply, generation.firstRawReply,
            generation.retried, generation.voiceExampleLimitUsed
        )
        result.addProperty("answer", generation.turn.reply)
        generation.turn.reaction?.let { result.add("reaction", gson.toJsonTree(it)) }
    } catch (failure: UnoriginalGhostReplyException) {
        result.recordAttempt(failure.prompt, failure.lastRawReply, failure.firstRawReply, failure.retried, 0)
        result.addProperty("error", failure.message)
    }
    val bridgeReply = checkNotNull(response)
    return result.apply {
        addProperty("model", bridgeReply.get("model")?.asString ?: NANO_MODEL_ID)
        bridgeReply.get("model_label")?.let { add("model_label", it) }
        bridgeReply.get("model_ready_ms")?.let { add("model_ready_ms", it) }
        (bridgeReply.get("bridge_elapsed_ms") ?: bridgeReply.get("elapsed_ms"))?.let { add("bridge_elapsed_ms", it) }
        addProperty("elapsed_ms", started.elapsedNow().inWholeMilliseconds)
    }
}

private fun JsonObject.recordAttempt(
    prompt: GhostReplyPrompt,
    rawReply: String,
    firstRawReply: String?,
    retried: Boolean,
    voiceExampleLimit: Int
) {
    addProperty("system", prompt.systemInstruction)
    addProperty("prompt", prompt.userMessage)
    addProperty("rawResponse", rawReply)
    firstRawReply?.let { addProperty("firstRawResponse", it) }
    addProperty("retried", retried)
    addProperty("voiceExampleLimit", voiceExampleLimit)
}

private fun JsonObject.text(key: String): String {
    val value = get(key)
    require(value is JsonPrimitive && value.isString) { "Missing or invalid string field: $key" }
    return value.asString
}

private fun bridgePayload(prompt: GhostReplyPrompt, tokens: Int, cachedPrefix: Boolean): JsonObject {
    val user = if (cachedPrefix) prompt.userMessage.removePrefix(prompt.personaPrefix) else prompt.userMessage
    val payload = mutableMapOf(
        "model" to NANO_MODEL_ID,
        "request_style" to "in_app",
        "temperature" to 0,
        "max_tokens" to tokens,
        "enable_thinking" to false,
        "messages" to listOf(
            mapOf("role" to "system", "content" to prompt.systemInstruction),
            mapOf("role" to "user", "content" to user)
        )
    )
    if (cachedPrefix) payload["persona_prefix"] = prompt.personaPrefix
    return gson.toJsonTree(payload).asJsonObject
}

private fun callBridge(payload: JsonObject): JsonObject {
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
        return connection.inputStream.bufferedReader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
    } finally {
        connection.disconnect()
    }
}
