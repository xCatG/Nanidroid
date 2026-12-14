package com.cattailsw.nanidroid.llm

import kotlinx.coroutines.flow.MutableStateFlow

/** Script replies and publish progress independently to exercise callers without ML Kit. */
class FakeGhostLlmBackend(
    var onWarmUp: suspend () -> GhostLlmResult = { GhostLlmResult.Ready("", "Fake") },
    var onGenerate: suspend (GhostLlmRequest) -> GhostLlmResult = { GhostLlmResult.Ready("Reply", "Fake") }
) : GhostLlmBackend {
    override val downloadState = MutableStateFlow<NanoDownloadState>(NanoDownloadState.Idle)
    val requests = mutableListOf<GhostLlmRequest>()
    var warmUpCalls = 0
        private set
    var releaseCalls = 0
        private set
    var closed = false
        private set

    override suspend fun warmUp(): GhostLlmResult {
        if (closed) return GhostLlmResult.Unavailable
        warmUpCalls++
        return onWarmUp()
    }

    override suspend fun generate(request: GhostLlmRequest): GhostLlmResult {
        if (closed) return GhostLlmResult.Unavailable
        requests += request
        return onGenerate(request)
    }

    override fun release() {
        releaseCalls++
        downloadState.value = NanoDownloadState.Idle
    }

    override fun close() {
        closed = true
        downloadState.value = NanoDownloadState.Idle
    }
}
