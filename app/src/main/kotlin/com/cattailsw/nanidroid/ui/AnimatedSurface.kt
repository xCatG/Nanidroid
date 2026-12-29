package com.cattailsw.nanidroid.ui

import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ImageBitmap
import com.cattailsw.nanidroid.ghost.ComposedSurface
import com.cattailsw.nanidroid.runtime.MoveCoordinateSpace
import com.cattailsw.nanidroid.runtime.MoveGeometryResolver
import com.cattailsw.nanidroid.runtime.SurfaceImageBounds
import com.cattailsw.nanidroid.runtime.SurfaceVisual

/** Immutable draw instructions; images are decoded once when the catalog is loaded. */
internal data class AnimatedSurface(
    val parts: List<Part>,
    val coordinates: MoveCoordinateSpace,
) {
    data class Part(val image: ImageBitmap, val x: Int, val y: Int, val blendMode: BlendMode)

    val originX get() = coordinates.originX
    val originY get() = coordinates.originY
    val width get() = coordinates.width
    val height get() = coordinates.height
    val collisionSurfaceId get() = coordinates.displayedBaseId
    val offsetX get() = coordinates.offsetX
    val offsetY get() = coordinates.offsetY

    companion object {
        fun resolve(logicalId: Int, visual: SurfaceVisual?, images: Map<Int, ComposedSurface>,
            fallbackId: Int, bounds: Map<Int, SurfaceImageBounds> = imageBounds(images)): AnimatedSurface? {
            val geometry = MoveGeometryResolver.resolve(logicalId, visual, bounds, fallbackId)
                ?: return null
            val base = images.getValue(geometry.coordinates.displayedBaseId)
            val parts = mutableListOf<Part>()
            fun append(image: ComposedSurface, x: Int, y: Int, behind: Boolean = false) {
                val blend = if (behind) BlendMode.DstOver else BlendMode.SrcOver
                val body = Part(image.image, x, y, blend)
                // Drawing behind the destination puts the first part closest to it.
                if (!behind) parts += body
                image.overlay?.let { parts += Part(it.image, x + it.x, y + it.y, blend) }
                if (behind) parts += body
            }
            append(base, base.originX, base.originY)
            geometry.layers.forEach { layer ->
                append(images.getValue(layer.surfaceId), layer.x, layer.y, layer.method == "interpolate")
            }
            return AnimatedSurface(parts, geometry.coordinates)
        }

        fun imageBounds(images: Map<Int, ComposedSurface>): Map<Int, SurfaceImageBounds> =
            images.mapValues { (_, image) ->
                SurfaceImageBounds(image.originX, image.originY, image.image.width, image.image.height)
            }
    }
}
