package com.cattailsw.nanidroid.llm

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.GenAiException.ErrorCode
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerationConfig
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.TextPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NanoGhostLlmBackendTest {
    private val request = GhostLlmRequest(null, userMessage = "hello")
    private val fastLabel = "Gemini Nano Fast"
    private val defaultLabel = "Gemini Nano"
    private val configs = mutableListOf<GenerationConfig?>()
    private val warnings = mutableListOf<String>()

    private fun TestScope.backend(primary: Model, fallback: Model? = null) = NanoGhostLlmBackend(
        factory = { config ->
            configs += config
            if (config != null) primary else checkNotNull(fallback)
        },
        dispatcher = StandardTestDispatcher(testScheduler),
        timeoutMs = 500,
        warn = warnings::add
    )

    @Test
    fun lazyStableFastClientWarmsOnceAndMapsRequestDefaults() = runTest {
        val model = Model()
        val backend = backend(model)
        assertTrue(configs.isEmpty())
        assertEquals(NanoDownloadState.Idle, backend.downloadState.value)

        assertEquals(GhostLlmResult.Ready("", fastLabel), backend.warmUp())
        assertTrue(model.requests.isEmpty())
        assertEquals(GhostLlmResult.Ready("answer", fastLabel), backend.generate(request))
        val config = checkNotNull(configs.single()).modelConfig
        assertEquals(ModelReleaseStage.STABLE, config.releaseStage)
        assertEquals(ModelPreference.FAST, config.preference)
        assertEquals(1, model.warmUps)
        assertEquals(NanoDownloadState.Ready(fastLabel), backend.downloadState.value)
        with(model.requests.single()) {
            assertNull(systemInstruction)
            assertNull(promptPrefix)
            assertEquals(TextPart("hello"), contents.single().parts.single())
            assertEquals(96, maxOutputTokens)
            assertEquals(0f, temperature, 0f)
            assertFalse(enableThinking)
        }
        backend.close()
    }

    @Test
    fun preservesSeparateSystemPrefixUserAndGenerationOptions() = runTest {
        val model = Model()
        val backend = backend(model)
        val custom = GhostLlmRequest("system", "context", "message", 123, 0.25f, enableThinking = true)

        assertEquals(GhostLlmResult.Ready("answer", fastLabel), backend.generate(custom))

        with(model.requests.single()) {
            assertEquals("system", systemInstruction?.textString)
            assertEquals("context", promptPrefix?.textString)
            assertEquals(TextPart("message"), contents.single().parts.single())
            assertEquals(123, maxOutputTokens)
            assertEquals(0.25f, temperature, 0f)
            assertTrue(enableThinking)
        }
        backend.close()
    }

    @Test
    fun unavailableFastClientIsClosedAndDeviceDefaultIsReused() = runTest {
        val fast = Model(FeatureStatus.UNAVAILABLE)
        val fallback = Model()
        val backend = backend(fast, fallback)

        repeat(2) {
            assertEquals(GhostLlmResult.Ready("answer", defaultLabel), backend.generate(request))
        }

        assertEquals(2, configs.size)
        assertNull(configs.last())
        assertEquals(1, fast.closes)
        assertEquals(0, fast.warmUps)
        assertEquals(1, fallback.warmUps)
        assertEquals(2, fallback.requests.size)
        assertEquals(NanoDownloadState.Ready(defaultLabel), backend.downloadState.value)
        backend.close()
        assertEquals(1, fallback.closes)
    }

    @Test
    fun timeoutCheckingFallbackCannotRestoreReadyForTheReleasedFastModel() = runTest {
        val fast = Model()
        val fallback = Model().apply { onCheck = { awaitCancellation() } }
        val backend = backend(fast, fallback)
        assertEquals(GhostLlmResult.Ready("", fastLabel), backend.warmUp())
        fast.status = FeatureStatus.UNAVAILABLE
        assertEquals(GhostLlmResult.TimedOut(), backend.warmUp())
        assertEquals(1, fast.closes)
        assertEquals(NanoDownloadState.Idle, backend.downloadState.value)

        fallback.onCheck = {}
        assertEquals(GhostLlmResult.Ready("answer", defaultLabel), backend.generate(request))
        assertEquals(2, configs.size)
        backend.close()
    }

    @Test
    fun unsupportedFastCheckAndUnavailableDefaultReturnUnavailableWithoutLooping() = runTest {
        val fast = Model().apply { onCheck = { throw sdkError(ErrorCode.NOT_SUPPORTED) } }
        val fallback = Model(FeatureStatus.UNAVAILABLE)
        val backend = backend(fast, fallback)

        assertEquals(GhostLlmResult.Unavailable, backend.warmUp())
        assertEquals(GhostLlmResult.Unavailable, backend.generate(request))
        assertEquals(NanoDownloadState.Unavailable, backend.downloadState.value)
        assertEquals(2, configs.size)
        assertEquals(1, fast.closes)
        assertTrue(fallback.requests.isEmpty())
        backend.close()
    }

    @Test
    fun checkingIsBusyAndLaterCallsShareOneDownloadAndWarmUp() = runTest {
        val checked = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val model = Model(FeatureStatus.DOWNLOADABLE).apply {
            onCheck = { checked.await() }
            events = flow {
                emit(DownloadStatus.DownloadStarted(200L))
                emit(DownloadStatus.DownloadProgress(75L))
                finish.await()
                status = FeatureStatus.AVAILABLE
                emit(DownloadStatus.DownloadCompleted)
                error("Collection should stop at the first terminal event")
            }
        }
        val backend = backend(model)
        val first = async { backend.warmUp() }
        runCurrent()
        assertEquals(NanoDownloadState.Checking, backend.downloadState.value)

        assertEquals(GhostLlmResult.Busy(), backend.generate(request))
        checked.complete(Unit)
        runCurrent()

        assertEquals(GhostLlmResult.Downloading(null, fastLabel), first.await())
        assertEquals(NanoDownloadState.Downloading(37, fastLabel), backend.downloadState.value)
        assertEquals(GhostLlmResult.Downloading(37, fastLabel), backend.generate(request))
        assertEquals(1, model.downloads)
        assertTrue(model.requests.isEmpty())
        assertEquals(0, model.warmUps)

        finish.complete(Unit)
        runCurrent()
        assertEquals(NanoDownloadState.Ready(fastLabel), backend.downloadState.value)
        assertEquals(1, model.warmUps)
        assertEquals(GhostLlmResult.Ready("answer", fastLabel), backend.generate(request))
        assertEquals(1, model.warmUps)
        backend.close()
    }

    @Test
    fun indeterminateAndExcessProgressOnFallbackHaveSafePercentages() = runTest {
        val knownSize = CompletableDeferred<Unit>()
        val fallback = Model(FeatureStatus.DOWNLOADABLE).apply {
            events = flow {
                emit(DownloadStatus.DownloadStarted(0L))
                emit(DownloadStatus.DownloadProgress(10L))
                knownSize.await()
                emit(DownloadStatus.DownloadStarted(100L))
                emit(DownloadStatus.DownloadProgress(120L))
                awaitCancellation()
            }
        }
        val backend = backend(Model(FeatureStatus.UNAVAILABLE), fallback)
        assertEquals(GhostLlmResult.Downloading(null, defaultLabel), backend.warmUp())
        runCurrent()
        assertEquals(NanoDownloadState.Downloading(null, defaultLabel), backend.downloadState.value)
        knownSize.complete(Unit)
        runCurrent()
        assertEquals(NanoDownloadState.Downloading(100, defaultLabel), backend.downloadState.value)
        backend.close()
        runCurrent()
    }

    @Test
    fun externallyDownloadingModelIsRecheckedWithoutStartingAnotherDownload() = runTest {
        val model = Model(FeatureStatus.DOWNLOADING)
        val backend = backend(model)
        assertEquals(GhostLlmResult.Downloading(null, fastLabel), backend.generate(request))
        assertEquals(NanoDownloadState.Downloading(null, fastLabel), backend.downloadState.value)
        assertEquals(0, model.downloads)
        model.status = FeatureStatus.AVAILABLE
        assertEquals(GhostLlmResult.Ready("answer", fastLabel), backend.generate(request))
        backend.close()
    }

    @Test
    fun failedCallbackAndThrownDownloadAllowRetryWithoutExposingSdkText() = runTest {
        val model = Model(FeatureStatus.DOWNLOADABLE).apply {
            events = flowOf(DownloadStatus.DownloadFailed(sdkError(ErrorCode.UNKNOWN)))
        }
        val backend = backend(model)
        backend.warmUp()
        runCurrent()
        assertEquals(
            NanoDownloadState.Failed("GenAiException (${ErrorCode.UNKNOWN})"),
            backend.downloadState.value
        )

        model.events = flow { error("private message") }
        backend.warmUp()
        runCurrent()
        assertEquals(NanoDownloadState.Failed("IllegalStateException"), backend.downloadState.value)

        model.events = flowOf(DownloadStatus.DownloadCompleted)
        backend.warmUp()
        runCurrent()
        assertEquals(NanoDownloadState.Ready(fastLabel), backend.downloadState.value)
        assertEquals(3, model.downloads)
        backend.close()
    }

    @Test
    fun contentionQuotaAndBackgroundRestrictionsAreRetryableBusy() = runTest {
        val model = Model()
        val backend = backend(model)
        val codes = listOf(
            ErrorCode.BUSY,
            ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED,
            ErrorCode.BACKGROUND_USE_BLOCKED
        )
        for (code in codes) {
            model.onGenerate = { throw sdkError(code) }
            assertEquals(GhostLlmResult.Busy(retryable = true), backend.generate(request))
            assertEquals(NanoDownloadState.Ready(fastLabel), backend.downloadState.value)
        }
        assertEquals(1, configs.size)
        backend.close()
    }

    @Test
    fun failuresClassifyTransientAndPermanentErrorsWithoutLeakingPrompts() = runTest {
        val model = Model()
        val backend = backend(model)
        val cases = listOf(ErrorCode.RESPONSE_GENERATION_ERROR to true, ErrorCode.REQUEST_TOO_LARGE to false)
        for ((code, retryable) in cases) {
            model.onGenerate = { throw sdkError(code) }
            assertEquals(GhostLlmResult.Failed("GenAiException ($code)", retryable), backend.generate(request))
        }
        model.onGenerate = { error("private prompt") }
        assertEquals(GhostLlmResult.Failed("IllegalStateException", retryable = false), backend.generate(request))
        model.onGenerate = { "  " }
        assertEquals(GhostLlmResult.Failed("Empty model response", retryable = true), backend.generate(request))
        assertEquals(NanoDownloadState.Ready(fastLabel), backend.downloadState.value)
        backend.close()
    }

    @Test
    fun explicitWarmUpReportsErrorsButOptionalWarmUpDoesNotBlockGeneration() = runTest {
        val model = Model()
        val backend = backend(model)
        model.onCheck = { throw sdkError(ErrorCode.BUSY) }
        assertEquals(GhostLlmResult.Busy(), backend.warmUp())
        assertTrue(backend.downloadState.value is NanoDownloadState.Failed)
        model.onCheck = {}
        model.onWarmUp = { throw sdkError(ErrorCode.BACKGROUND_USE_BLOCKED) }
        assertEquals(GhostLlmResult.Busy(), backend.warmUp())
        model.onWarmUp = { error("private message") }
        assertEquals(GhostLlmResult.Ready("answer", fastLabel), backend.generate(request))
        assertEquals("Warm-up failed: IllegalStateException", warnings.single())
        backend.close()
    }

    @Test
    fun timeoutsReleaseTheClientAndDoNotLeaveItChecking() = runTest {
        val model = Model()
        val backend = backend(model)
        model.onCheck = { awaitCancellation() }
        assertEquals(GhostLlmResult.TimedOut(), backend.warmUp())
        assertEquals(NanoDownloadState.Idle, backend.downloadState.value)
        model.onCheck = {}
        model.onGenerate = { awaitCancellation() }
        assertEquals(GhostLlmResult.TimedOut(), backend.generate(request))
        assertEquals(NanoDownloadState.Ready(fastLabel), backend.downloadState.value)
        model.onGenerate = { "next" }
        assertEquals(GhostLlmResult.Ready("next", fastLabel), backend.generate(request))
        backend.close()
    }

    @Test
    fun cancellationFromModelIsRethrownAcrossAllCallPhases() = runTest {
        val model = Model()
        val backend = backend(model)
        model.onCheck = { throw CancellationException("check") }
        expectCancellation("check") { backend.warmUp() }
        assertEquals(NanoDownloadState.Idle, backend.downloadState.value)
        model.onCheck = {}
        model.onWarmUp = { throw CancellationException("warm") }
        expectCancellation("warm") { backend.generate(request) }
        assertTrue(model.requests.isEmpty())
        model.onWarmUp = {}
        model.onGenerate = { throw CancellationException("generate") }
        expectCancellation("generate") { backend.generate(request) }
        backend.close()
    }

    @Test
    fun callerCancellationAndShorterDeadlinesCancelTheActualWork() = runTest {
        val model = Model()
        var cancellations = 0
        model.onGenerate = {
            try {
                awaitCancellation()
            } finally {
                cancellations++
            }
        }
        val backend = backend(model)
        var callerSawCancellation = false
        val caller = launch {
            try {
                backend.generate(request)
            } catch (cancelled: CancellationException) {
                callerSawCancellation = true
                throw cancelled
            }
        }
        runCurrent()
        caller.cancelAndJoin()
        runCurrent()
        assertTrue(callerSawCancellation)
        assertEquals(1, cancellations)
        try {
            withTimeout(50) { backend.generate(request) }
            error("Caller timeout was swallowed")
        } catch (_: TimeoutCancellationException) {
            runCurrent()
            assertEquals(2, cancellations)
        }
        model.onGenerate = { "again" }
        assertEquals(GhostLlmResult.Ready("again", fastLabel), backend.generate(request))
        backend.close()
    }

    @Test
    fun closeCancelsDownloadBeforeClosingClientAndNeverReopensIt() = runTest {
        var cancelled = false
        val model = Model(FeatureStatus.DOWNLOADABLE).apply {
            events = flow {
                try {
                    awaitCancellation()
                } finally {
                    assertEquals(0, closes)
                    cancelled = true
                }
            }
        }
        val backend = backend(model)
        backend.warmUp()
        runCurrent()
        assertFalse(cancelled)
        backend.close()
        backend.close()
        runCurrent()
        assertTrue(cancelled)
        assertEquals(NanoDownloadState.Idle, backend.downloadState.value)
        assertEquals(1, model.closes)
        assertEquals(GhostLlmResult.Unavailable, backend.warmUp())
        assertEquals(GhostLlmResult.Unavailable, backend.generate(request))
        assertEquals(1, configs.size)
    }

    @Test
    fun concurrentGenerationReturnsBusyWithoutAdvancingTimeOrInterruptingFirstCall() = runTest {
        val answer = CompletableDeferred<String>()
        val model = Model().apply { onGenerate = { answer.await() } }
        val backend = backend(model)
        val first = async { backend.generate(request) }
        runCurrent()
        assertEquals(1, model.requests.size)

        val second = async { backend.generate(request) }
        runCurrent()
        assertTrue(second.isCompleted)
        assertEquals(GhostLlmResult.Busy(retryable = true), second.await())
        assertTrue(first.isActive)
        assertEquals(1, model.requests.size)

        answer.complete("first")
        assertEquals(GhostLlmResult.Ready("first", fastLabel), first.await())
        backend.close()
    }

    @Test
    fun releaseCancelsGenerationAndRecreatesAClientOnlyOnTheNextRequest() = runTest {
        val first = Model().apply { onGenerate = { awaitCancellation() } }
        val next = Model()
        val models = ArrayDeque(listOf(first, next))
        val backend = NanoGhostLlmBackend(
            factory = { models.removeFirst() },
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val caller = async { backend.generate(request) }
        runCurrent()
        assertEquals(1, first.requests.size)

        backend.release()
        assertEquals(GhostLlmResult.Unavailable, caller.await())
        assertEquals(1, first.closes)
        assertEquals(1, models.size)
        assertEquals(NanoDownloadState.Idle, backend.downloadState.value)

        assertEquals(GhostLlmResult.Ready("answer", fastLabel), backend.generate(request))
        assertEquals(1, next.requests.size)
        assertEquals(1, next.warmUps)
        backend.release()
        assertEquals(1, next.closes)
        backend.close()
        assertEquals(GhostLlmResult.Unavailable, backend.warmUp())
    }

    @Test
    fun immediateWarmUpAfterReleaseWaitsForTheOldDownloadToUnwind() = runTest {
        val finishCleanup = CompletableDeferred<Unit>()
        val old = Model(FeatureStatus.DOWNLOADABLE).apply {
            events = flow {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { finishCleanup.await() }
                }
            }
        }
        val next = Model()
        val models = ArrayDeque(listOf(old, next))
        val backend = NanoGhostLlmBackend(
            factory = { models.removeFirst() },
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        assertEquals(GhostLlmResult.Downloading(null, fastLabel), backend.warmUp())
        runCurrent()
        backend.release()
        val retry = async { backend.warmUp() }
        runCurrent()
        assertFalse(retry.isCompleted)
        assertEquals(0, old.closes)
        assertEquals(1, models.size)

        finishCleanup.complete(Unit)
        assertEquals(GhostLlmResult.Ready("", fastLabel), retry.await())
        assertEquals(1, old.closes)
        assertEquals(1, next.warmUps)
        assertEquals(NanoDownloadState.Ready(fastLabel), backend.downloadState.value)
        backend.close()
    }

    @Test
    fun closeDuringGenerationReturnsUnavailableToActiveCaller() = runTest {
        val model = Model().apply { onGenerate = { awaitCancellation() } }
        val backend = backend(model)
        val caller = async { backend.generate(request) }
        runCurrent()
        assertEquals(1, model.requests.size)
        backend.close()
        runCurrent()
        assertEquals(GhostLlmResult.Unavailable, caller.await())
        assertEquals(1, model.closes)
        assertEquals(NanoDownloadState.Idle, backend.downloadState.value)
    }

    private suspend fun expectCancellation(message: String, call: suspend () -> GhostLlmResult) {
        try {
            error("Unexpected result: ${call()}")
        } catch (cancelled: CancellationException) {
            assertEquals(message, cancelled.message)
        }
    }

    private fun sdkError(code: Int) = GenAiException("private prompt", null, code)

    private class Model(var status: Int = FeatureStatus.AVAILABLE) : NanoModel {
        var onCheck: suspend () -> Unit = {}
        var onWarmUp: suspend () -> Unit = {}
        var onGenerate: suspend () -> String? = { "answer" }
        var events: Flow<DownloadStatus> = flow { error("Unexpected download") }
        val requests = mutableListOf<GenerateContentRequest>()
        var downloads = 0
        var warmUps = 0
        var closes = 0

        override suspend fun checkStatus(): Int {
            onCheck()
            return status
        }

        override fun download(): Flow<DownloadStatus> {
            downloads++
            return events
        }

        override suspend fun warmUp() {
            warmUps++
            onWarmUp()
        }

        override suspend fun generate(request: GenerateContentRequest): String? {
            requests += request
            return onGenerate()
        }

        override fun close() {
            closes++
        }
    }
}
