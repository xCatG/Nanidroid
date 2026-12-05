package com.cattailsw.nanidroid.data

interface BootStateStore {
    suspend fun recordActivation(directoryId: String): Boolean
    suspend fun clearActivation(directoryId: String): Unit = error("Activation clearing is unavailable")
    suspend fun consumeOnboarding(): Boolean
}
