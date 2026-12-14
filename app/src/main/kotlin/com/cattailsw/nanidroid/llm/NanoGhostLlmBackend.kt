package com.cattailsw.nanidroid.llm

import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.GenAiException.ErrorCode
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerationConfig
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.PromptPrefix
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface NanoModelFactory {
    /** A null config selects the device's default client. */
    fun create(config: GenerationConfig?): NanoModel
}

internal interface NanoModel : AutoCloseable {
    suspend fun checkStatus(): Int

    fun download(): Flow<DownloadStatus>

    suspend fun warmUp()

    suspend fun generate(request: GenerateContentRequest): String?
}

private class MlKitNanoModel(config: GenerationConfig?) : NanoModel {
    private val client = if (config == null) Generation.getClient() else Generation.getClient(config)

    override suspend fun checkStatus() = client.checkStatus()

    override fun download() = client.download()

    override suspend fun warmUp() = client.warmup()

    override suspend fun generate(request: GenerateContentRequest) =
        client.generateContent(request).candidates.firstOrNull()?.text

    override fun close() = client.close()
}

internal class NanoGhostLlmBackend(
    private val factory: NanoModelFactory = NanoModelFactory(::MlKitNanoModel),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeoutMs: Long = 15_000L,
    private val warn: (String) -> Unit = { Log.w("NanoGhostLlmBackend", it) }
) : GhostLlmBackend {
    private var closed = false
    private var client: Client? = null
    private val mutex = Mutex()
    private val state = MutableStateFlow<NanoDownloadState>(NanoDownloadState.Idle)
    override val downloadState = state.asStateFlow()

    private var model: NanoModel? = null
    private var usingDefault = false
    private var warmedUp = false
    private var downloadJob: Job? = null
    private val label get() = if (usingDefault) "Gemini Nano" else "Gemini Nano Fast"

    private inner class Client {
        val lifetime = SupervisorJob()
        val scope = CoroutineScope(lifetime + dispatcher)
        val released = CompletableDeferred<Unit>()

        init {
            lifetime.invokeOnCompletion {
                // The download and any generation have both unwound. Only now allow a new client.
                releaseModel()
                usingDefault = false
                downloadJob = null
                state.value = NanoDownloadState.Idle
                released.complete(Unit)
            }
        }
    }

    private suspend fun acquire(): Client? {
        while (true) {
            val current = synchronized(this) {
                if (closed) return null
                client?.takeUnless { it.released.isCompleted } ?: Client().also { client = it }
            }
            if (current.lifetime.isActive) return current
            current.released.await()
        }
    }

    override fun release() {
        synchronized(this) { client }?.lifetime?.cancel()
    }

    override fun close() {
        synchronized(this) { closed = true }
        release()
    }

    private fun releaseModel() {
        val previous = model
        model = null
        warmedUp = false
        try {
            previous?.close()
        } catch (error: Exception) {
            warn("Close failed: ${error.description()}")
        }
    }

    override suspend fun warmUp() = execute(null)

    override suspend fun generate(request: GhostLlmRequest) = execute(request)

    private suspend fun execute(request: GhostLlmRequest?): GhostLlmResult {
        currentCoroutineContext().ensureActive()
        val current = acquire() ?: return GhostLlmResult.Unavailable
        val call = current.scope.async {
            if (!mutex.tryLock()) return@async GhostLlmResult.Busy()
            try {
                withTimeoutOrNull(timeoutMs) { useModel(request, current.scope) } ?: GhostLlmResult.TimedOut()
            } finally {
                mutex.unlock()
            }
        }
        return try {
            call.await()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive || current.lifetime.isActive) throw cancelled
            GhostLlmResult.Unavailable
        } finally {
            // The backend owns the call so release() can cancel it. Also respect caller cancellation.
            call.cancel()
        }
    }

    private suspend fun useModel(request: GhostLlmRequest?, scope: CoroutineScope): GhostLlmResult {
        var previous = state.value
        if (previous is NanoDownloadState.Downloading && downloadJob?.isActive == true) {
            return GhostLlmResult.Downloading(previous.percent, previous.modelLabel)
        }

        state.value = NanoDownloadState.Checking
        try {
            var status = checkStatus()
            if (status == FeatureStatus.UNAVAILABLE && !usingDefault) {
                releaseModel()
                // A cancelled fallback check must never restore the released client's state.
                previous = NanoDownloadState.Idle
                usingDefault = true
                status = checkStatus()
            }
            return when (status) {
                FeatureStatus.AVAILABLE -> {
                    state.value = NanoDownloadState.Ready(label)
                    val active = checkNotNull(model)
                    warmUpOnce(active, bestEffort = request != null)
                    if (request == null) return GhostLlmResult.Ready("", label)
                    val text = active.generate(request.toPrompt())
                    if (text.isNullOrBlank()) {
                        GhostLlmResult.Failed("Empty model response", retryable = true)
                    } else {
                        GhostLlmResult.Ready(text, label)
                    }
                }

                FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                    warmedUp = false
                    state.value = NanoDownloadState.Downloading(null, label)
                    if (status == FeatureStatus.DOWNLOADABLE) {
                        val active = checkNotNull(model)
                        downloadJob = scope.launch { download(active) }
                    }
                    GhostLlmResult.Downloading(null, label)
                }

                else -> {
                    warmedUp = false
                    state.value = NanoDownloadState.Unavailable
                    GhostLlmResult.Unavailable
                }
            }
        } catch (cancelled: CancellationException) {
            state.compareAndSet(NanoDownloadState.Checking, previous)
            throw cancelled
        } catch (error: Exception) {
            state.compareAndSet(NanoDownloadState.Checking, NanoDownloadState.Failed(error.description()))
            return error.toResult()
        }
    }

    private suspend fun checkStatus(): Int = try {
        val active = model ?: factory.create(if (usingDefault) null else fastConfig()).also { model = it }
        active.checkStatus()
    } catch (error: GenAiException) {
        if (error.toResult() == GhostLlmResult.Unavailable) FeatureStatus.UNAVAILABLE else throw error
    }

    private fun fastConfig() = generationConfig {
        modelConfig = modelConfig {
            releaseStage = ModelReleaseStage.STABLE
            preference = ModelPreference.FAST
        }
    }

    private suspend fun warmUpOnce(active: NanoModel, bestEffort: Boolean) {
        if (warmedUp) return
        try {
            active.warmUp()
            warmedUp = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!bestEffort) throw error
            warn("Warm-up failed: ${error.description()}")
        }
    }

    // While this job owns the download, requests can still return the latest progress immediately.
    private suspend fun download(active: NanoModel) {
        var total = 0L
        val outcome = try {
            val terminal = active.download().first { event ->
                when (event) {
                    is DownloadStatus.DownloadStarted -> {
                        total = event.bytesToDownload
                        state.value = NanoDownloadState.Downloading(null, label)
                    }

                    is DownloadStatus.DownloadProgress -> {
                        val percent = if (total > 0) {
                            (event.totalBytesDownloaded * 100.0 / total).toInt().coerceIn(0, 100)
                        } else {
                            null
                        }
                        state.value = NanoDownloadState.Downloading(percent, label)
                    }

                    else -> return@first true
                }
                false
            }
            when (terminal) {
                DownloadStatus.DownloadCompleted -> NanoDownloadState.Ready(label)
                is DownloadStatus.DownloadFailed -> NanoDownloadState.Failed(terminal.e.description())
                else -> error("Unexpected download status")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            NanoDownloadState.Failed(error.description())
        }
        mutex.withLock {
            state.value = outcome
            if (outcome is NanoDownloadState.Ready) {
                withTimeoutOrNull(timeoutMs) { warmUpOnce(active, bestEffort = true) }
            }
        }
    }
}

private fun GhostLlmRequest.toPrompt() = generateContentRequest(TextPart(userMessage)) {
    systemInstruction = this@toPrompt.systemInstruction?.let(::SystemInstruction)
    if (this@toPrompt.promptPrefix.isNotEmpty()) promptPrefix = PromptPrefix(this@toPrompt.promptPrefix)
    maxOutputTokens = this@toPrompt.maxOutputTokens
    temperature = this@toPrompt.temperature
    enableThinking = this@toPrompt.enableThinking
}

// SDK messages may contain user input. Only expose the exception type and code.
private fun Exception.description() =
    if (this is GenAiException) "GenAiException ($errorCode)" else javaClass.simpleName

private fun Exception.toResult(): GhostLlmResult = when ((this as? GenAiException)?.errorCode) {
    ErrorCode.BUSY, ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED, ErrorCode.BACKGROUND_USE_BLOCKED ->
        GhostLlmResult.Busy()

    ErrorCode.NOT_AVAILABLE, ErrorCode.NOT_SUPPORTED -> GhostLlmResult.Unavailable

    ErrorCode.REQUEST_PROCESSING_ERROR, ErrorCode.RESPONSE_PROCESSING_ERROR, ErrorCode.RESPONSE_GENERATION_ERROR,
    ErrorCode.CANCELLED, ErrorCode.CACHE_PROCESSING_ERROR -> GhostLlmResult.Failed(description(), retryable = true)

    else -> GhostLlmResult.Failed(description(), retryable = false)
}
