package com.cattailsw.nanidroid.llm

/** Model availability is independent of the outcome of an individual generation. */
sealed interface NanoDownloadState {
    data object Idle : NanoDownloadState

    data object Checking : NanoDownloadState

    data class Downloading(val percent: Int?, val modelLabel: String) : NanoDownloadState

    data class Ready(val modelLabel: String) : NanoDownloadState

    data object Unavailable : NanoDownloadState

    data class Failed(val message: String) : NanoDownloadState
}
