package com.cattailsw.nanidroid.ghost

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shares an application-owned install attempt and keeps the first successful result. */
internal class BundledGhostInstall(private val scope: CoroutineScope, private val install: suspend () -> File) {
    private val lock = Mutex()
    private var attempt: Deferred<File>? = null

    suspend fun await(): File {
        val current = lock.withLock {
            attempt?.takeUnless { it.isCancelled }
                ?: scope.async(start = CoroutineStart.LAZY) { install() }.also { attempt = it }
        }
        return current.await()
    }
}
