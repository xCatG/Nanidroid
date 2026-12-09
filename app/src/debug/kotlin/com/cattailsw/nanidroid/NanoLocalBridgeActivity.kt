package com.cattailsw.nanidroid

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Debug-only loopback HTTP server exposing on-device Gemini Nano over `adb forward`. */
class NanoLocalBridgeActivity : ComponentActivity() {
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var statusText by mutableStateOf("Starting bridge on 127.0.0.1:$PORT...")
    private var requestCount by mutableIntStateOf(0)
    private var lastDetail by mutableStateOf("Waiting for requests")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Nanidroid Gemini Nano ADB Bridge", style = MaterialTheme.typography.titleLarge)
                        Text(statusText, style = MaterialTheme.typography.bodyMedium)
                        Text("Requests handled: $requestCount", style = MaterialTheme.typography.bodyMedium)
                        Text(lastDetail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        startServer()
    }

    override fun onDestroy() {
        serverJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        super.onDestroy()
    }

    private fun startServer() {
        serverJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val socket = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = socket
                statusText = "Listening on 127.0.0.1:$PORT (forward with: adb forward tcp:$PORT tcp:$PORT)"
                Log.i(TAG, "Bridge listening on 127.0.0.1:$PORT")
                while (isActive) {
                    val client = socket.accept()
                    launch { handleClient(client) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isActive) {
                    Log.w(TAG, "Bridge server stopped: ${error.javaClass.simpleName}", error)
                    statusText = "Bridge stopped: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
    }

    private suspend fun handleClient(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val requestLine = readLineCrLf(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeJson(output, 400, errorJson("Malformed request line"))
                return
            }
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            var contentLength = 0
            while (true) {
                val header = readLineCrLf(input) ?: break
                if (header.isEmpty()) break
                val colon = header.indexOf(':')
                if (colon > 0) {
                    val name = header.substring(0, colon).trim().lowercase()
                    if (name == "content-length") {
                        contentLength = header.substring(colon + 1).trim().toIntOrNull() ?: 0
                    }
                }
            }
            val bodyBytes = if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)
            val body = String(bodyBytes, StandardCharsets.UTF_8)

            when {
                method == "GET" && (path == "/v1/models" || path == "/health") -> {
                    val response = JSONObject()
                        .put("object", "list")
                        .put(
                            "data",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", MODEL_ID)
                                    .put("object", "model")
                            )
                        )
                    writeJson(output, 200, response.toString())
                }

                method == "POST" && path == "/v1/chat/completions" -> {
                    handleChatCompletion(body, output)
                }

                else -> {
                    writeJson(output, 404, errorJson("Unknown endpoint: $method $path"))
                }
            }
        }
    }

    private suspend fun handleChatCompletion(body: String, output: OutputStream) {
        val startedAt = SystemClock.elapsedRealtime()
        val json = try {
            JSONObject(body)
        } catch (error: Exception) {
            writeJson(output, 400, errorJson("Invalid JSON: ${error.message}"))
            return
        }
        val messages = json.optJSONArray("messages")
        if (messages == null || messages.length() == 0) {
            writeJson(output, 400, errorJson("Missing messages array"))
            return
        }

        val requestedThinking = json.opt("enable_thinking") as? Boolean
        if (json.has("enable_thinking") && requestedThinking == null) {
            writeJson(output, 400, errorJson("enable_thinking must be a boolean"))
            return
        }
        val inAppStyle = json.optString("request_style") == "in_app"
        val systemParts = mutableListOf<String>()
        val conversationParts = mutableListOf<String>()
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            val role = message.optString("role")
            val text = message.optString("content")
            val content = if (inAppStyle) text else text.trim()
            if (content.isEmpty()) continue
            if (role == "system") {
                systemParts += content
            } else {
                conversationParts += if (role == "assistant") "Assistant: $content" else content
            }
        }
        val userText = conversationParts.joinToString("\n\n").ifBlank { "Hello." }
        val systemText = systemParts.joinToString("\n\n").ifBlank { null }
        val requestedTemp = if (json.has("temperature")) json.optDouble("temperature").toFloat() else null
        val requestedMaxTokens = if (json.has("max_tokens")) json.optInt("max_tokens") else 256

        try {
            var modelReadyAt = startedAt
            var modelLabel: String? = null
            val callResult = withSharedNanoFastModel { model ->
                modelReadyAt = SystemClock.elapsedRealtime()
                modelLabel = (sharedNanoDownloadState().value as? NanoDownloadState.Ready)?.modelLabel
                val prefix = json.optString("persona_prefix")
                val request = if ((inAppStyle || json.has("persona_prefix")) && systemText != null) {
                    nanoRequest(systemText, prefix, userText, requestedMaxTokens.coerceIn(16, 1024))
                } else if (systemText != null) {
                    generateContentRequest(SystemInstruction(systemText), TextPart(userText)) {
                        if (requestedThinking != null) enableThinking = requestedThinking
                        if (requestedTemp != null) temperature = requestedTemp
                        maxOutputTokens = requestedMaxTokens.coerceIn(16, 1024)
                    }
                } else {
                    generateContentRequest(TextPart(userText)) {
                        if (requestedThinking != null) enableThinking = requestedThinking
                        if (requestedTemp != null) temperature = requestedTemp
                        maxOutputTokens = requestedMaxTokens.coerceIn(16, 1024)
                    }
                }
                model.generateContent(request).candidates.firstOrNull()?.text.orEmpty()
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            when (callResult) {
                is NanoCallResult.Ready -> {
                    requestCount += 1
                    lastDetail = "Last reply in ${elapsedMs}ms (${callResult.value.length} chars)"
                    val response = JSONObject()
                        .put("id", "nano-$startedAt")
                        .put("object", "chat.completion")
                        .put("model_ready_ms", modelReadyAt - startedAt)
                        .put("elapsed_ms", elapsedMs)
                        .put("model", MODEL_ID)
                        .put("model_label", modelLabel)
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject()
                                    .put("index", 0)
                                    .put(
                                        "message",
                                        JSONObject()
                                            .put("role", "assistant")
                                            .put("content", callResult.value)
                                    )
                                    .put("finish_reason", "stop")
                            )
                        )
                    writeJson(output, 200, response.toString())
                }

                is NanoCallResult.Downloading -> {
                    lastDetail = "Model downloading (${callResult.percent ?: "?"}%)"
                    writeJson(output, 503, errorJson("Gemini Nano is downloading (${callResult.percent ?: "?"}%)"))
                }

                NanoCallResult.Unavailable -> {
                    lastDetail = "Model unavailable"
                    writeJson(output, 503, errorJson("Gemini Nano is unavailable on this device"))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Bridge inference failed: ${error.javaClass.simpleName}", error)
            lastDetail = "Error: ${error.javaClass.simpleName}: ${error.message}"
            writeJson(output, 500, errorJson("${error.javaClass.simpleName}: ${error.message}"))
        }
    }

    private fun readLineCrLf(input: BufferedInputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.UTF_8.name())
            if (byte == '\n'.code) break
            if (byte != '\r'.code) buffer.write(byte)
        }
        return buffer.toString(StandardCharsets.UTF_8.name())
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(result, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == length) result else result.copyOf(offset)
    }

    private fun writeJson(output: OutputStream, statusCode: Int, jsonBody: String) {
        val reason = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            503 -> "Service Unavailable"
            else -> "Internal Server Error"
        }
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 $statusCode $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun errorJson(message: String): String =
        JSONObject().put("error", JSONObject().put("message", message)).toString()

    private companion object {
        private const val TAG = "NanoLocalBridge"
        private const val PORT = 18080
        private const val MODEL_ID = "gemini-nano"
    }
}
