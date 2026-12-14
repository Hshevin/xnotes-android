@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
// The same internal layout API as Android's LatexInternals.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.xnotes.iosapp.math

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import com.hrm.latex.parser.IncrementalLatexParser
import com.hrm.latex.parser.model.LatexNode
import com.hrm.latex.renderer.font.MathFontProviderFactory
import com.hrm.latex.renderer.layout.LatexRenderResult
import com.hrm.latex.renderer.layout.LatexRenderer
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexTheme
import com.hrm.latex.renderer.model.toContext
import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.MathBox
import com.xnotes.core.text.TableStyle
import com.xnotes.iosapp.toByteArray
import com.xnotes.platform.ios.CgMath
import com.xnotes.platform.ios.CgMathEngine
import com.xnotes.platform.ios.MainWork
import kotlinx.cinterop.*
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import platform.CoreGraphics.*
import platform.Foundation.NSLock
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import kotlin.math.ceil
import kotlin.math.hypot

fun installMath() {
    CgMath.engine = MathEngine
}

private data class Formula(val latex: String, val sizePt: Double, val display: Boolean, val color: Rgba)
private class Setting(val box: MathBox, val result: LatexRenderResult)

/** A formula as a picture for Compose text, [width] and [height] in the caller's sp. */
internal class MathPicture(val image: ImageBitmap, val width: Double, val height: Double)

/** [latex] inked in [color], or null when it will not set or would paint in colours of its own. */
internal fun mathPicture(latex: String, sizeSp: Double, display: Boolean, color: Rgba, scale: Double): MathPicture? =
    MathEngine.picture(latex, sizeSp, display, color, scale)

/**
 * Formulas are set and painted on the main thread alone: the library sets its words with Compose's text
 * engine, whose style cache the interface shares and nothing guards. Boxes and pictures are kept for any thread.
 */
private object MathEngine : CgMathEngine {
    private val lock = NSLock()
    private val density = Density(1f)
    private val text = TextMeasurer(createFontFamilyResolver(), density, LayoutDirection.Ltr)
    private val fonts = mathFonts()
    private val metrics = MathFontProviderFactory.create(fonts)
    /** Main thread only. */
    private val layouts = LinkedHashMap<Formula, Setting?>()
    private val boxes = LinkedHashMap<Formula, MathBox?>()
    private val rasters = LinkedHashMap<Pair<Formula, Double>, CGImageRef>()
    private var cachedBytes = 0L
    private val black = Rgba(0, 0, 0)

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        return try { block() } finally { lock.unlock() }
    }

    override fun measure(latex: String, sizePt: Double, display: Boolean): MathBox? =
        box(Formula(latex, sizePt, display, black))

    private fun box(key: Formula): MathBox? {
        locked { if (key in boxes) return boxes[key] }
        val box = MainWork.run { setting(key)?.box }
        locked {
            if (boxes.size >= 4096) boxes.remove(boxes.keys.first())
            boxes[key] = box
        }
        return box
    }

    fun picture(latex: String, sizeSp: Double, display: Boolean, color: Rgba, scale: Double): MathPicture? {
        val plain = runCatching {
            IncrementalLatexParser().apply { append(latex) }.getCurrentDocument().children.none { root -> root.fold(false) { found, n -> found || n.ownsColor() } }
        }.getOrDefault(false)
        if (!plain) return null
        val setting = setting(Formula(latex, sizeSp / TableStyle.PX_PER_PT, display, color)) ?: return null
        val image = runCatching { raster(setting, scale) }.getOrNull() ?: return null
        return try {
            val png = UIImagePNGRepresentation(UIImage.imageWithCGImage(image)) ?: return null
            MathPicture(Image.makeFromEncoded(png.toByteArray()).toComposeImageBitmap(), setting.box.width, setting.box.height)
        } finally { CGImageRelease(image) }
    }

    private fun LatexNode.ownsColor(): Boolean = when (this) {
        is LatexNode.Color, is LatexNode.ColorBox, is LatexNode.Hyperlink, is LatexNode.Command -> true
        is LatexNode.Enclose -> "mathcolor" in attributes || "mathbackground" in attributes
        else -> false
    }

    private fun setting(key: Formula): Setting? {
        if (key.latex.isBlank() || key.sizePt <= 0 || !key.sizePt.isFinite()) return null
        if (key in layouts) return layouts.remove(key).also { layouts[key] = it }
        val value = runCatching {
            val source = if (key.display) "\\displaystyle ${key.latex}" else key.latex
            val nodes = IncrementalLatexParser().apply { append(source) }.getCurrentDocument().children
            if (nodes.isEmpty()) return@runCatching null
            val config = LatexConfig(fontSize = (key.sizePt * TableStyle.PX_PER_PT).sp,
                theme = LatexTheme.light(color = Color(key.color.toArgb()), backgroundColor = Color.Transparent))
            val result = LatexRenderer.measure(nodes, config.toContext(false, fonts, metrics), text, density)
            val baseline = (result.layout.baseline + result.verticalPadding).toDouble()
            val box = MathBox(result.canvasWidth.toDouble(), baseline, result.canvasHeight - baseline)
            if (result.layout.width > 0 && result.layout.height > 0 && box.width.isFinite() && box.height.isFinite())
                Setting(box, result) else null
        }.getOrNull()
        if (layouts.size >= 48) layouts.remove(layouts.keys.first())
        layouts[key] = value
        return value
    }

    override fun draw(cg: CGContextRef, latex: String, x: Double, baseline: Double, sizePt: Double, color: Rgba, display: Boolean): Boolean {
        val scale = CGContextGetCTM(cg).useContents { maxOf(hypot(a, b), hypot(c, d)) }
        // At least Android's PDF export resolution, then follow the zoom up to its 8x bucket.
        val factor = when {
            scale <= 3.0 -> 3.0
            scale <= 4.0 -> 4.0
            else -> 8.0
        }
        val box = box(Formula(latex, sizePt, display, black)) ?: return false
        val image = imageFor(Formula(latex, sizePt, display, color), factor) ?: return false
        CGContextSaveGState(cg)
        try {
            CGContextTranslateCTM(cg, x, baseline + box.descent)
            CGContextScaleCTM(cg, 1.0, -1.0)
            CGContextSetInterpolationQuality(cg, kCGInterpolationHigh)
            CGContextDrawImage(cg, CGRectMake(0.0, 0.0, box.width, box.height), image)
        } finally {
            CGContextRestoreGState(cg)
            CGImageRelease(image)
        }
        return true
    }

    private val colorSpace = checkNotNull(CGColorSpaceCreateWithName(kCGColorSpaceSRGB))

    // As on Android, bound the raster cache by bytes. A drawing thread keeps its own reference
    // until CGContextDrawImage has returned, even if another worker evicts the cache entry.
    private fun imageFor(key: Formula, factor: Double): CGImageRef? {
        val id = key to factor
        fun kept(): CGImageRef? = rasters.remove(id)?.let {
            rasters[id] = it
            CGImageRetain(it)
        }
        locked { kept() }?.let { return it }
        val image = MainWork.run { runCatching { setting(key)?.let { raster(it, factor) } }.getOrNull() } ?: return null
        return locked {
            // Two workers can have asked for the same one.
            kept()?.also { CGImageRelease(image) } ?: keep(id, image)
        }
    }

    private fun keep(id: Pair<Formula, Double>, image: CGImageRef): CGImageRef {
        fun bytes(value: CGImageRef) = (CGImageGetBytesPerRow(value) * CGImageGetHeight(value)).toLong()
        val cost = bytes(image)
        val budget = 32L shl 20
        if (cost <= budget) {
            while (cachedBytes + cost > budget) {
                val old = checkNotNull(rasters.remove(rasters.keys.first()))
                cachedBytes -= bytes(old)
                CGImageRelease(old)
            }
            rasters[id] = checkNotNull(CGImageRetain(image))
            cachedBytes += cost
        }
        return image
    }

    /** Skia paints directly into Core Graphics' transparent RGBA storage, with no PNG round trip. */
    private fun raster(setting: Setting, factor: Double): CGImageRef? {
        val width = setting.box.width
        val height = setting.box.height
        val scale = minOf(factor, 4096.0 / maxOf(width, height))
        val w = ceil(width * scale).toInt().coerceAtLeast(1)
        val h = ceil(height * scale).toInt().coerceAtLeast(1)
        val context = CGBitmapContextCreate(null, w.toULong(), h.toULong(), 8u, w.toULong() * 4u, colorSpace,
            kCGBitmapByteOrder32Big or CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value) ?: return null
        try {
            val pixels = CGBitmapContextGetData(context) ?: return null
            val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
            val surface = Surface.makeRasterDirect(info, pixels.rawValue, w * 4)
            try {
                val canvas = surface.canvas
                canvas.clear(0)
                canvas.scale((w / width).toFloat(), (h / height).toFloat())
                val r = setting.result
                CanvasDrawScope().draw(density, LayoutDirection.Ltr, canvas.asComposeCanvas(), Size(r.canvasWidth, r.canvasHeight)) {
                    r.layout.draw(this, r.horizontalPadding, r.verticalPadding)
                }
            } finally { surface.close() }
            return CGBitmapContextCreateImage(context)
        } finally { CGContextRelease(context) }
    }
}
