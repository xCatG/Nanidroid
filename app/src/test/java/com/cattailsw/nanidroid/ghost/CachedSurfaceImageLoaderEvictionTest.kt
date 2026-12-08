package com.cattailsw.nanidroid.ghost

import androidx.compose.ui.graphics.ImageBitmap
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CachedSurfaceImageLoaderEvictionTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun evictionDuringDecodeCannotRepopulateCacheOrEvictAnotherGhost() = runBlocking {
        val directory = folder.newFolder("ghost")
        val target = File(directory, "surface0.png")
        val sibling = File(folder.newFolder("ghost-other"), target.name)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val loader = CachedSurfaceImageLoader { file ->
            if (file == target && calls.incrementAndGet() == 1) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ImageBitmap::class.java)) { _, _, _ ->
                error("The cache should not call image methods")
            } as ImageBitmap
        }
        val other = loader.load(sibling)
        val old = async { loader.load(target) }
        try {
            assertTrue(
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    started.await(5, TimeUnit.SECONDS)
                }
            )
            loader.evictDirectory(directory)
        } finally {
            release.countDown()
        }
        val fresh = loader.load(target)
        assertNotSame(old.await(), fresh)
        assertSame(fresh, loader.load(target))
        assertSame(other, loader.load(sibling))
        assertEquals(2, calls.get())
    }

    @Test
    fun evictionMatchesSymlinkAliasesInBothDirectionsAndIsolatesSiblings() = runBlocking {
        val root = folder.newFolder("aliases")
        val realDir = File(root, "real").apply { mkdirs() }
        val siblingDir = File(root, "real-sibling").apply { mkdirs() }
        val linkDir = File(root, "link")
        try {
            Files.createSymbolicLink(linkDir.toPath(), realDir.toPath())
        } catch (error: Exception) {
            assumeNoException("Creating links requires platform support", error)
        }
        val realFile = File(realDir, "surface0.png")
        val linkFile = File(linkDir, "surface0.png")
        val siblingFile = File(siblingDir, "surface0.png")
        val calls = AtomicInteger()
        val loader = CachedSurfaceImageLoader {
            calls.incrementAndGet()
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ImageBitmap::class.java)) { _, _, _ ->
                error("The cache should not call image methods")
            } as ImageBitmap
        }

        val siblingImage = loader.load(siblingFile)
        val loadedViaLink = loader.load(linkFile)
        assertSame(loadedViaLink, loader.load(linkFile))
        assertEquals(2, calls.get())

        loader.evictDirectory(realDir)
        val reloadedViaLink = loader.load(linkFile)
        assertNotSame(loadedViaLink, reloadedViaLink)
        assertSame(siblingImage, loader.load(siblingFile))
        assertEquals(3, calls.get())

        val loadedViaReal = loader.load(realFile)
        assertSame(loadedViaReal, loader.load(realFile))
        loader.evictDirectory(linkDir)
        val reloadedViaReal = loader.load(realFile)
        assertNotSame(loadedViaReal, reloadedViaReal)
        assertSame(siblingImage, loader.load(siblingFile))
        assertEquals(5, calls.get())
    }
}
