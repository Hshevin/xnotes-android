package com.xnotes.gl

import com.xnotes.core.geometry.Flip
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.CanvasRaster
import com.xnotes.core.model.ImageData
import com.xnotes.core.model.ImageItem

internal data class ImageDrawSnapshot(
    val source: ImageData,
    val rect: Rect,
    val orientation: Int,
    val angle: Double,
    val flip: Flip,
    val part: Rect?,
) {
    fun screenEdge(zoom: Double): Double {
        val turned = orientation % 180 != 0
        val width = if (turned) rect.h else rect.w
        val height = if (turned) rect.w else rect.h
        val crop = part?.takeIf { it.w > 0.0 && it.h > 0.0 }
        return CanvasRaster.sourceEdge(source, width * zoom / (crop?.w ?: 1.0), height * zoom / (crop?.h ?: 1.0))
    }

    companion object {
        fun capture(item: ImageItem) = ImageDrawSnapshot(
            item.image, item.rect, item.orientation, item.angle, item.flip, item.part,
        )
    }
}
