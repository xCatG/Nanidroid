package com.cattailsw.nanidroid.ghost

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BundledGhostInstallTest {
    @Test
    fun concurrentCallersShareFailureAndNextCallRetriesAndCachesSuccess() = runTest {
        val installed = File("nanidroid")
        val failure = IOException("Disk full")
        val releaseFirstAttempt = CompletableDeferred<Unit>()
        var attempts = 0
        val applicationJob = SupervisorJob()
        val applicationScope = CoroutineScope(applicationJob + StandardTestDispatcher(testScheduler))
        try {
            val install = BundledGhostInstall(applicationScope) {
                if (++attempts == 1) {
                    releaseFirstAttempt.await()
                    throw failure
                }
                installed
            }

            val first = async { runCatching { install.await() } }
            val second = async { runCatching { install.await() } }
            runCurrent()
            assertEquals(1, attempts)
            releaseFirstAttempt.complete(Unit)
            assertEquals("Disk full", first.await().exceptionOrNull()?.message)
            assertEquals("Disk full", second.await().exceptionOrNull()?.message)

            assertSame(installed, install.await())
            assertSame(installed, install.await())
            assertEquals(2, attempts)
        } finally {
            applicationJob.cancel()
        }
    }
}
