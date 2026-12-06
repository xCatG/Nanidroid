package com.cattailsw.nanidroid

import android.app.Instrumentation
import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cattailsw.nanidroid.data.PreferencesLastGhostStore
import com.cattailsw.nanidroid.runtime.BUNDLED_GHOST_ID
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StartupRecoveryTest {
    @Test fun startupRemovesAbandonedImportWithoutTouchingPublishedGhost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val files = instrumentation.targetContext.filesDir
        val suffix = System.nanoTime().toString()
        val attempt = File(files, "import-staging/attempt-startup-$suffix")
        val published = File(files, "ghost/startup-test-$suffix")
        try {
            assertTrue(attempt.mkdirs())
            File(attempt, "source.nar").writeText("incomplete")
            assertTrue(published.mkdirs())
            File(published, "sentinel").writeText("published")

            val app = Instrumentation.newApplication(
                NanidroidApplication::class.java,
                instrumentation.targetContext
            ) as NanidroidApplication
            val started = SystemClock.elapsedRealtime()
            instrumentation.runOnMainSync { app.onCreate() }
            assertTrue(
                "Application.onCreate blocked the UI thread",
                SystemClock.elapsedRealtime() - started < 2_000
            )

            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (attempt.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
            assertFalse("Abandoned attempt survived startup", attempt.exists())
            assertEquals("published", File(published, "sentinel").readText())
        } finally {
            attempt.deleteRecursively()
            published.deleteRecursively()
        }
    }

    @Test fun failedRecoveryDoesNotPreventReadingPublishedGhost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val files = instrumentation.targetContext.filesDir
        val suffix = System.nanoTime().toString()
        val attempt = File(files, "import-staging/attempt-unsafe-$suffix")
        val outside = File(files, "startup-outside-$suffix")
        val published = File(files, "ghost/startup-test-$suffix")
        try {
            assertTrue(attempt.mkdirs())
            assertTrue(outside.mkdirs())
            File(outside, "sentinel").writeText("outside")
            Files.createSymbolicLink(File(attempt, "link").toPath(), outside.toPath())
            assertTrue(published.mkdirs())
            File(published, "sentinel").writeText("published")

            val app = Instrumentation.newApplication(
                NanidroidApplication::class.java,
                instrumentation.targetContext
            ) as NanidroidApplication
            instrumentation.runOnMainSync { app.onCreate() }
            assertTrue(runCatching { runBlocking { app.ghostImporter.recoverAbandonedAttempts() } }.isFailure)

            assertEquals("published", File(published, "sentinel").readText())
            assertEquals("outside", File(outside, "sentinel").readText())
        } finally {
            Files.deleteIfExists(File(attempt, "link").toPath())
            attempt.deleteRecursively()
            outside.deleteRecursively()
            published.deleteRecursively()
        }
    }

    @Test
    fun startupSweepsInterruptedRemovalWithoutTouchingPublishedGhost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val files = context.filesDir
        val suffix = System.nanoTime().toString()
        val removedId = "startup-removed-$suffix"
        val tx = File(files, "delete-staging/tx-startup-$suffix")
        val payloadMaster = File(tx, "payload/ghost/master")
        val published = File(files, "ghost/startup-delete-keep-$suffix")
        val preferences = context.getSharedPreferences("last_ghost", Context.MODE_PRIVATE)
        val lastStore = PreferencesLastGhostStore(preferences)
        val previousSelection = lastStore.read()
        try {
            assertTrue(payloadMaster.mkdirs())
            File(payloadMaster, "descript.txt").writeText("name,Removed Ghost\n")
            File(tx, "meta.txt").writeText("1\n$removedId")
            assertTrue(published.mkdirs())
            File(published, "sentinel").writeText("published")
            lastStore.write(removedId)

            val app = Instrumentation.newApplication(NanidroidApplication::class.java, context) as NanidroidApplication
            val started = SystemClock.elapsedRealtime()
            instrumentation.runOnMainSync { app.onCreate() }
            assertTrue(
                "Application.onCreate blocked the UI thread",
                SystemClock.elapsedRealtime() - started < 2_000
            )

            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (tx.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
            assertFalse("Interrupted removal survived startup", tx.exists())
            assertEquals(BUNDLED_GHOST_ID, lastStore.read())
            assertEquals("published", File(published, "sentinel").readText())
        } finally {
            tx.deleteRecursively()
            published.deleteRecursively()
            if (previousSelection == null) {
                assertTrue(preferences.edit().remove("last_ghost").commit())
            } else {
                lastStore.write(previousSelection)
            }
        }
    }
}
