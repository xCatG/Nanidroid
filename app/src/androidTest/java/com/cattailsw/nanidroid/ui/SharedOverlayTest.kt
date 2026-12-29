package com.cattailsw.nanidroid.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cattailsw.nanidroid.ghost.ComposedSurface
import com.cattailsw.nanidroid.ghost.ShellCatalog
import com.cattailsw.nanidroid.ghost.SurfaceComposer
import com.cattailsw.nanidroid.ghost.SurfaceDefinitions
import com.cattailsw.nanidroid.ghost.SurfaceImageLoader
import com.cattailsw.nanidroid.ghost.SurfaceLayer
import com.cattailsw.nanidroid.runtime.SurfaceVisual
import com.cattailsw.nanidroid.testing.OwnedFixtureDirectoryRule
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedOverlayTest {
    @get:Rule val fixtures = OwnedFixtureDirectoryRule()

    private fun image(width: Int, height: Int, color: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.asImageBitmap()

    private val body = image(6, 4, Color.RED)
    private val smile = image(2, 2, Color.BLUE)
    private val frown = image(2, 2, Color.GREEN)

    private suspend fun entries(vararg elements: String): Map<Int, ComposedSurface> {
        val shell = fixtures.directory("master")
        val images = mapOf("body.png" to body, "smile.png" to smile, "frown.png" to frown)
        images.keys.forEach { File(shell, it).writeBytes(byteArrayOf(1)) }
        val loader = SurfaceImageLoader { images.getValue(it.name) }
        val text = elements.mapIndexed { id, element ->
            "surface$id\n{\nelement0,base,body.png,0,0\nelement1,$element\n}"
        }.joinToString("\n")
        val catalog = ShellCatalog(emptyMap(), SurfaceDefinitions.parse(text), shell)
        return elements.indices.associateWith { id ->
            requireNotNull(SurfaceComposer.composeBase(catalog, id, loader, shareOverlay = true))
        }
    }

    @Test fun entriesShareOneBodyAndKeepTheirOwnFaceAndBounds() = runBlocking {
        val images = entries("overlay,smile.png,2,1", "overlay,frown.png,4,2")
        val first = AnimatedSurface.resolve(0, null, images, 0)!!
        val second = AnimatedSurface.resolve(1, null, images, 0)!!
        for (surface in listOf(first, second)) {
            assertEquals(6, surface.width)
            assertEquals(4, surface.height)
            assertEquals(2, surface.parts.size)
            assertSame(body, surface.parts.first().image)
        }
        assertEquals(AnimatedSurface.Part(smile, 2, 1, BlendMode.SrcOver), first.parts.last())
        assertEquals(AnimatedSurface.Part(frown, 4, 2, BlendMode.SrcOver), second.parts.last())
    }

    @Test fun interpolatedAnimationDrawsTheFaceBehindTheStageBeforeItsBody() = runBlocking {
        val images = entries("overlay,smile.png,2,1") + (10 to ComposedSurface(frown, 0, 0))
        val visual = SurfaceVisual(10, listOf(SurfaceLayer(0, "interpolate", -1, 1)), 0, 0)
        val rendered = AnimatedSurface.resolve(10, visual, images, 10)!!
        assertEquals(-1, rendered.originX)
        assertEquals(0, rendered.originY)
        assertEquals(6, rendered.width)
        assertEquals(5, rendered.height)
        assertEquals(
            listOf(
                AnimatedSurface.Part(frown, 0, 0, BlendMode.SrcOver),
                AnimatedSurface.Part(smile, 1, 2, BlendMode.DstOver),
                AnimatedSurface.Part(body, -1, 1, BlendMode.DstOver)
            ),
            rendered.parts
        )
    }

    @Test fun protrudingOrInterpolatedStaticElementsStillFlatten() = runBlocking {
        body.asAndroidBitmap().setPixel(3, 1, Color.TRANSPARENT)
        val images = entries("overlay,smile.png,5,1", "interpolate,frown.png,2,1")
        val wider = AnimatedSurface.resolve(0, null, images, 0)!!
        assertEquals(7, wider.width)
        assertEquals(Color.BLUE, wider.parts.single().image.asAndroidBitmap().getPixel(6, 1))
        val behind = AnimatedSurface.resolve(1, null, images, 0)!!.parts.single().image.asAndroidBitmap()
        assertEquals(Color.RED, behind.getPixel(2, 1))
        assertEquals(Color.GREEN, behind.getPixel(3, 1))
    }
}
