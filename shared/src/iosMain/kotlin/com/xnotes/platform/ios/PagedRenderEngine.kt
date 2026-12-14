package com.xnotes.platform.ios

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Rgba
import com.xnotes.nativelibs.PdfiumDocument
import kotlin.math.roundToInt

/**
 * Composes CSS-semantics PDF colour filters (contrast → invert → brightness → sepia → multiply → screen)
 * into a single 4×5 colour matrix matching `com.xnotes.canvas.PdfColorFilter`.
 */
data class IosPdfColorFilter(
    val contrast: Int = 100,
    val invert: Int = 0,
    val brightness: Int = 100,
    val sepia: Int = 0,
    val multiply: Rgba = Rgba(255, 255, 255),
    val screen: Rgba = Rgba(0, 0, 0),
    val keepImages: Boolean = true,
) {
    val isIdentity: Boolean
        get() = contrast == 100 && invert == 0 && brightness == 100 && sepia == 0 &&
            multiply.rgbEquals(MULTIPLY_OFF) && screen.rgbEquals(SCREEN_OFF)

    private val matrix: FloatArray by lazy { buildMatrix() }

    /** Whether this filter turns black light (as an invert does). */
    val lightensBlack: Boolean
        get() = !isIdentity && (matrix[4] + matrix[9] + matrix[14]) / 3f > 127.5f

    /** Transforms packed ARGB pixels in place, preserving each pixel's alpha channel. */
    fun applyToArgbPixels(pixels: IntArray) = applyToArgbPixels(pixels, null)

    internal fun applyToArgbPixels(pixels: IntArray, preserve: BooleanArray?) {
        if (isIdentity || pixels.isEmpty()) return
        val m = matrix
        val m00 = m[0]; val m01 = m[1]; val m02 = m[2]; val m04 = m[4]
        val m10 = m[5]; val m11 = m[6]; val m12 = m[7]; val m14 = m[9]
        val m20 = m[10]; val m21 = m[11]; val m22 = m[12]; val m24 = m[14]
        for (i in pixels.indices) {
            if (preserve != null && preserve[i]) continue
            val argb = pixels[i]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val nr = (m00 * r + m01 * g + m02 * b + m04).toInt().coerceIn(0, 255)
            val ng = (m10 * r + m11 * g + m12 * b + m14).toInt().coerceIn(0, 255)
            val nb = (m20 * r + m21 * g + m22 * b + m24).toInt().coerceIn(0, 255)
            pixels[i] = (argb and ALPHA_MASK) or (nr shl 16) or (ng shl 8) or nb
        }
    }

    private fun buildMatrix(): FloatArray {
        var m = IDENTITY
        if (contrast != 100) m = concat(contrastMatrix(contrast / 100f), m)
        if (invert != 0) m = concat(invertMatrix(invert / 100f), m)
        if (brightness != 100) m = concat(brightnessMatrix(brightness / 100f), m)
        if (sepia != 0) m = concat(sepiaMatrix(sepia / 100f), m)
        if (!multiply.rgbEquals(MULTIPLY_OFF)) m = concat(multiplyMatrix(multiply), m)
        if (!screen.rgbEquals(SCREEN_OFF)) m = concat(screenMatrix(screen), m)
        return m
    }

    companion object {
        private const val ALPHA_MASK: Int = 0xFF000000.toInt()
        private val MULTIPLY_OFF = Rgba(255, 255, 255)
        private val SCREEN_OFF = Rgba(0, 0, 0)

        val NONE = IosPdfColorFilter()
        val DARK_INVERT = IosPdfColorFilter(invert = 92, contrast = 105)
        val SEPIA_WARM = IosPdfColorFilter(sepia = 45, brightness = 98)

        private val IDENTITY = floatArrayOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )

        private fun Rgba.rgbEquals(o: Rgba): Boolean = r == o.r && g == o.g && b == o.b

        private fun contrastMatrix(c: Float): FloatArray {
            val t = 127.5f * (1f - c)
            return floatArrayOf(
                c, 0f, 0f, 0f, t,
                0f, c, 0f, 0f, t,
                0f, 0f, c, 0f, t,
                0f, 0f, 0f, 1f, 0f,
            )
        }

        private fun invertMatrix(i: Float): FloatArray {
            val s = 1f - 2f * i
            val t = 255f * i
            return floatArrayOf(
                s, 0f, 0f, 0f, t,
                0f, s, 0f, 0f, t,
                0f, 0f, s, 0f, t,
                0f, 0f, 0f, 1f, 0f,
            )
        }

        private fun brightnessMatrix(b: Float): FloatArray = floatArrayOf(
            b, 0f, 0f, 0f, 0f,
            0f, b, 0f, 0f, 0f,
            0f, 0f, b, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )

        private fun sepiaMatrix(s: Float): FloatArray = floatArrayOf(
            1f - 0.607f * s, 0.769f * s, 0.189f * s, 0f, 0f,
            0.349f * s, 1f - 0.314f * s, 0.168f * s, 0f, 0f,
            0.272f * s, 0.534f * s, 1f - 0.869f * s, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )

        private fun multiplyMatrix(c: Rgba): FloatArray = floatArrayOf(
            c.r / 255f, 0f, 0f, 0f, 0f,
            0f, c.g / 255f, 0f, 0f, 0f,
            0f, 0f, c.b / 255f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )

        private fun screenMatrix(c: Rgba): FloatArray = floatArrayOf(
            1f - c.r / 255f, 0f, 0f, 0f, c.r.toFloat(),
            0f, 1f - c.g / 255f, 0f, 0f, c.g.toFloat(),
            0f, 0f, 1f - c.b / 255f, 0f, c.b.toFloat(),
            0f, 0f, 0f, 1f, 0f,
        )

        private fun concat(a: FloatArray, b: FloatArray): FloatArray {
            val out = FloatArray(20)
            for (r in 0 until 4) {
                val ar = r * 5
                for (c in 0 until 4) {
                    var v = 0f
                    for (k in 0 until 4) v += a[ar + k] * b[k * 5 + c]
                    out[ar + c] = v
                }
                var off = a[ar + 4]
                for (k in 0 until 4) off += a[ar + k] * b[k * 5 + 4]
                out[ar + 4] = off
            }
            return out
        }
    }
}

class PagedPdfRasterCache(
    private val maxBaseEntries: Int = 12,
    private val maxRegionEntries: Int = 8,
) : AutoCloseable {
    init {
        require(maxBaseEntries > 0 && maxRegionEntries > 0)
    }

    private data class BaseKey(
        val pdfIndex: Int,
        val turn: Int,
        val wide: Int,
        val high: Int,
        val filter: IosPdfColorFilter,
    )

    private data class RegionKey(
        val pdfIndex: Int,
        val turn: Int,
        val fullWide: Int,
        val fullHigh: Int,
        val clipX: Int,
        val clipY: Int,
        val clipW: Int,
        val clipH: Int,
        val filter: IosPdfColorFilter,
    )

    private val baseCache = LinkedHashMap<BaseKey, CgSurface>()
    private val regionCache = LinkedHashMap<RegionKey, CgSurface>()

    private class Images(val rects: FloatArray, val width: Float, val height: Float)
    private val images = mutableMapOf<Pair<Int, Int>, Images>()

    /** Map turned display points onto the full raster before intersecting this tile, as on Android. */
    private fun imageMask(
        pdf: PdfiumDocument, index: Int, turn: Int, fullW: Int, fullH: Int,
        x: Int, y: Int, width: Int, height: Int,
    ): BooleanArray? {
        val page = images.getOrPut(index to turn) {
            val rects = pdf.imageRects(index, turn) ?: return null
            if (rects.isEmpty()) return@getOrPut Images(rects, 0f, 0f)
            val (w, h) = pdf.pageSize(index)
            if (turn and 1 == 0) Images(rects, w.toFloat(), h.toFloat()) else Images(rects, h.toFloat(), w.toFloat())
        }
        if (page.width <= 0 || page.height <= 0) return null
        val sx = fullW / page.width
        val sy = fullH / page.height
        val rects = page.rects
        var mask: BooleanArray? = null
        for (i in rects.indices step 4) {
            val left = ((rects[i] * sx).roundToInt() - x).coerceIn(0, width)
            val top = ((rects[i + 1] * sy).roundToInt() - y).coerceIn(0, height)
            val right = ((rects[i + 2] * sx).roundToInt() - x).coerceIn(0, width)
            val bottom = ((rects[i + 3] * sy).roundToInt() - y).coerceIn(0, height)
            if (left >= right || top >= bottom) continue
            if (mask == null) mask = BooleanArray(width * height)
            for (row in top until bottom) mask.fill(true, row * width + left, row * width + right)
        }
        return mask
    }

    private fun render(
        pdf: PdfiumDocument, index: Int, turn: Int, fullW: Int, fullH: Int,
        x: Int, y: Int, width: Int, height: Int, filter: IosPdfColorFilter,
    ): CgSurface {
        val pixels = pdf.renderRegion(index, turn, fullW, fullH, x, y, width, height)
        val preserve = if (filter.keepImages && !filter.isIdentity)
            imageMask(pdf, index, turn, fullW, fullH, x, y, width, height) else null
        filter.applyToArgbPixels(pixels, preserve)
        return CgSurfaceFactory.opaqueArgb(pixels, width, height)
    }

    var baseRenderCount: Int = 0
        private set
    var regionRenderCount: Int = 0
        private set

    fun hasBase(
        pdfIndex: Int,
        turn: Int,
        wide: Int,
        high: Int,
        filter: IosPdfColorFilter = IosPdfColorFilter.NONE,
    ): Boolean = baseCache.containsKey(BaseKey(pdfIndex, turn, wide, high, filter))

    fun hasRegion(
        pdfIndex: Int,
        turn: Int,
        fullWide: Int,
        fullHigh: Int,
        clipX: Int,
        clipY: Int,
        clipW: Int,
        clipH: Int,
        filter: IosPdfColorFilter = IosPdfColorFilter.NONE,
    ): Boolean = regionCache.containsKey(
        RegionKey(pdfIndex, turn, fullWide, fullHigh, clipX, clipY, clipW, clipH, filter),
    )

    fun baseSurface(
        pdf: PdfiumDocument,
        pdfIndex: Int,
        turn: Int,
        wide: Int,
        high: Int,
        filter: IosPdfColorFilter = IosPdfColorFilter.NONE,
    ): CgSurface {
        val key = BaseKey(pdfIndex, turn, wide, high, filter)
        baseCache.remove(key)?.let { cached ->
            baseCache[key] = cached
            return cached
        }
        val surface = render(pdf, pdfIndex, turn, wide, high, 0, 0, wide, high, filter)
        baseRenderCount++
        putLru(baseCache, maxBaseEntries, key, surface)
        return surface
    }

    fun regionSurface(
        pdf: PdfiumDocument,
        pdfIndex: Int,
        turn: Int,
        fullWide: Int,
        fullHigh: Int,
        clipX: Int,
        clipY: Int,
        clipW: Int,
        clipH: Int,
        filter: IosPdfColorFilter = IosPdfColorFilter.NONE,
    ): CgSurface {
        val key = RegionKey(pdfIndex, turn, fullWide, fullHigh, clipX, clipY, clipW, clipH, filter)
        regionCache.remove(key)?.let { cached ->
            regionCache[key] = cached
            return cached
        }
        val surface = render(pdf, pdfIndex, turn, fullWide, fullHigh, clipX, clipY, clipW, clipH, filter)
        regionRenderCount++
        putLru(regionCache, maxRegionEntries, key, surface)
        return surface
    }

    fun clear() {
        for (surface in baseCache.values) surface.recycle()
        baseCache.clear()
        images.clear()
        for (surface in regionCache.values) surface.recycle()
        regionCache.clear()
    }

    override fun close() {
        clear()
    }

    private fun <K> putLru(cache: LinkedHashMap<K, CgSurface>, maxEntries: Int, key: K, surface: CgSurface) {
        while (cache.size >= maxEntries) {
            val eldest = cache.keys.firstOrNull() ?: break
            cache.remove(eldest)?.recycle()
        }
        cache[key] = surface
    }
}

data class SharpTileSpec(
    val clipRect: Rect,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val scale: Double,
)

fun computeSharpTile(
    pageCover: Rect,
    visibleInPage: Rect,
    zoomScale: Double,
    screenScale: Double,
    maxTilePx: Int = 2048,
    marginFraction: Double = 0.2,
): SharpTileSpec? {
    if (pageCover.w <= 0.0 || pageCover.h <= 0.0) return null
    if (visibleInPage.w <= 0.0 || visibleInPage.h <= 0.0) return null
    if (!zoomScale.isFinite() || zoomScale <= 0.0) return null
    if (!screenScale.isFinite() || screenScale <= 0.0) return null
    if (maxTilePx <= 0) return null

    val margin = marginFraction.coerceAtLeast(0.0)
    val padX = visibleInPage.w * margin
    val padY = visibleInPage.h * margin
    val left = maxOf(pageCover.left, visibleInPage.left - padX)
    val top = maxOf(pageCover.top, visibleInPage.top - padY)
    val right = minOf(pageCover.right, visibleInPage.right + padX)
    val bottom = minOf(pageCover.bottom, visibleInPage.bottom + padY)
    if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return null

    val clipW = right - left
    val clipH = bottom - top
    if (clipW <= 0.0 || clipH <= 0.0) return null

    val clipRect = Rect(left, top, clipW, clipH)
    val requestedScale = zoomScale * screenScale
    val maxClipDim = maxOf(clipW, clipH)
    val scale = if (maxClipDim * requestedScale > maxTilePx) {
        maxTilePx.toDouble() / maxClipDim
    } else {
        requestedScale
    }
    val pixelWidth = (clipW * scale).roundToInt().coerceIn(1, maxTilePx)
    val pixelHeight = (clipH * scale).roundToInt().coerceIn(1, maxTilePx)
    return SharpTileSpec(
        clipRect = clipRect,
        pixelWidth = pixelWidth,
        pixelHeight = pixelHeight,
        scale = scale,
    )
}

/**
 * Keep the PDF at display resolution even when a single bitmap would exceed the tile budget.
 * Anchor the grid to the page so a pan reuses existing tiles. One extra pixel on the trailing
 * edges covers fractional UIKit frame boundaries without changing the sampling grid.
 */
fun pdfDisplayTiles(cover: Rect, viewport: Rect, scale: Double, baseEdge: Int): List<SharpTileSpec> {
    if (!scale.isFinite() || scale <= 0.0 || maxOf(cover.w, cover.h) * scale <= baseEdge + 0.5) return emptyList()
    val left = maxOf(cover.left, viewport.left)
    val top = maxOf(cover.top, viewport.top)
    val right = minOf(cover.right, viewport.right)
    val bottom = minOf(cover.bottom, viewport.bottom)
    if (!(right > left && bottom > top)) return emptyList()

    val step = 1024
    fun cells(start: Double, end: Double): IntRange =
        kotlin.math.floor(start * scale / step).toInt() until kotlin.math.ceil(end * scale / step).toInt()
    val columns = cells(left - cover.left, right - cover.left)
    val rows = cells(top - cover.top, bottom - cover.top)
    return buildList {
        for (row in rows) for (column in columns) {
            val x = column * step.toDouble() / scale
            val y = row * step.toDouble() / scale
            val w = minOf(cover.w - x, (step + 1) / scale)
            val h = minOf(cover.h - y, (step + 1) / scale)
            if (w <= 0.0 || h <= 0.0) continue
            add(SharpTileSpec(Rect(cover.x + x, cover.y + y, w, h),
                (w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1), scale))
        }
    }
}
