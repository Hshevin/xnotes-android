package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.canvas.AxisSnap
import com.xnotes.canvas.Ruler
import com.xnotes.canvas.RulerButton
import com.xnotes.core.geometry.Pt
import com.xnotes.edit.PageSpace
import com.xnotes.pen.pencil.PencilSample
import kotlin.math.*

/** Ruler coordinates are viewport points. The document zoom affects its scale, never its position. */
internal class RulerGuide {
    val band = Ruler()
    var visible by mutableStateOf(false)
        private set
    var revision by mutableIntStateOf(0)
        private set
    var zoom by mutableDoubleStateOf(1.0)
    var measured by mutableStateOf<Measurement?>(null)
    data class Measurement(val tip: Pt, val length: Double)
    private var left = 0.0
    private var width = 0.0
    private var height = 0.0
    private val axes = AxisSnap()
    private var start = Pt.ZERO
    private var startAngle = 0.0
    private var anchor = Pt.ZERO
    private var pairStart = Pt.ZERO
    private var pairAngle = 0.0
    private var turning = 0
    private var movingPair = false
    var tracking = false
        private set
    val handleDistance get() = (min(width, height) * 0.3).coerceAtLeast(76.0)

    fun toggle() {
        if (tracking) return
        visible = !visible
        band.visible = visible
        if (!visible) measured = null
        revision++
    }

    /** The clear view is [w] by [h], starting [from] the left where the side panel ends. */
    fun layout(w: Double, h: Double, from: Double = 0.0) {
        if (!visible || w <= 0 || h <= 0) return
        if (w == width && h == height && from == left && band.initialized) return
        left = from
        width = w
        height = h
        if (!band.initialized) { band.placeDefault(w, h, 1.0); band.center += Pt(left, 0.0) }
        clamp()
    }

    private fun clamp() {
        band.clampCenter(left, 0.0, left + width, height)
        revision++
    }

    fun toggleLock(button: RulerButton) {
        if (tracking) return
        when (button) {
            RulerButton.LOCK_POS -> band.lockPosition = !band.lockPosition
            RulerButton.LOCK_ANGLE -> band.lockAngle = !band.lockAngle
        }
        revision++
    }

    fun contains(point: Pt) = visible && band.initialized && band.bodyContains(point)

    fun canStartFingers(points: List<Pt>, anyAlreadyDown: Boolean): Boolean =
        !anyAlreadyDown && points.size in 1..2 && points.all(::contains)

    fun begin(point: Pt, pencil: Boolean, time: Long): Boolean {
        if (!visible || !band.initialized || tracking) return false
        val handle = if (band.lockAngle) null else band.hitHandle(point, handleDistance, 24.0)
        if (handle == null && abs(band.signedAcross(point)) > band.thicknessPx / 2 - if (pencil) MAGNET else 0.0) return false
        start = band.center
        startAngle = band.angleRad
        anchor = start - point
        turning = when (handle) { 0 -> 1; 1 -> -1; else -> 0 }
        movingPair = false
        tracking = true
        axes.begin()
        axes.angle(startAngle, time)
        return true
    }

    fun pair(a: Pt, b: Pt, time: Long): Boolean {
        if (!tracking || turning != 0) return false
        pairStart = band.center - (a + b) / 2.0
        pairAngle = band.angleRad - atan2(b.y - a.y, b.x - a.x)
        movingPair = true
        axes.begin()
        axes.angle(band.angleRad, time)
        return true
    }

    fun move(point: Pt, other: Pt?, time: Long) {
        if (!tracking) return
        when {
            movingPair && other != null -> {
                if (!band.lockPosition) band.center = pairStart + (point + other) / 2.0
                if (!band.lockAngle && point.distanceTo(other) > 1.0) {
                    band.angleRad = axes.angle(pairAngle + atan2(other.y - point.y, other.x - point.x), time)
                }
            }
            turning != 0 -> {
                val v = (point - band.center) * turning.toDouble()
                if (v.length() > 1.0) band.angleRad = axes.angle(atan2(v.y, v.x), time)
            }
            !band.lockPosition -> band.center = point + anchor
        }
        clamp()
    }

    fun resumeSingle(point: Pt) {
        movingPair = false
        turning = 0
        anchor = band.center - point
    }

    fun finish(cancelled: Boolean) {
        if (!tracking) return
        if (cancelled) {
            band.center = start
            band.angleRad = startAngle
            clamp()
        }
        tracking = false
    }

    companion object { const val MAGNET = 12.0 }
}

/** Predicted Pencil samples use their own temporary engagement so they never steer real ink. */
internal class RulerStroke(private val guide: RulerGuide, private val space: PageSpace) {
    private var edge: Boolean? = null
    private var start: Pt? = null
    var followed = false
        private set

    fun apply(sample: PencilSample): PencilSample {
        val band = guide.band
        if (!guide.visible || !band.initialized) return sample
        val origin = (space as? InkSpace)?.origin ?: Pt.ZERO
        val v = (Pt(sample.x, sample.y) - origin) * space.zoom
        val across = band.signedAcross(v)
        val reach = band.thicknessPx / 2.0 + RulerGuide.MAGNET
        when (edge) {
            null -> if (abs(across) <= reach) edge = across >= 0
            true -> if (across > reach) edge = null
            false -> if (across < -reach) edge = null
        }
        val side = edge
        if (side == null) {
            start = null
            guide.measured = null
            return sample
        }
        followed = true
        val projected = band.projectToEdge(v, side)
        val first = start ?: projected.also { start = it }
        guide.measured = RulerGuide.Measurement(v, first.distanceTo(projected))
        val p = origin + projected / space.zoom
        return sample.copy(x = p.x, y = p.y)
    }

    fun predict(tail: List<PencilSample>): List<PencilSample> {
        val before = edge
        val anchor = start
        val last = guide.measured
        val used = followed
        return try { tail.map(::apply) } finally {
            edge = before
            start = anchor
            followed = used
            guide.measured = last
        }
    }

    fun finish() { guide.measured = null }
}
