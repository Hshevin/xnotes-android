package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Document
import com.xnotes.core.model.Page
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.platform.ios.paperRect

/**
 * Where each sheet lies. Rows are laid out as they read on screen, down the note or side by side when
 * [vertical] is off, and then turned into the view's own space: a view turned by [rotation] degrees
 * clockwise shows them upright again in that order.
 */
internal class PagePlacement(
    doc: Document,
    val pages: List<Page> = doc.pages.toList(),
    val mode: ViewingMode = ViewingMode.SINGLE,
    val rotation: Int = 0,
    val vertical: Boolean = true,
    /** The window's width over its height: side by side, a whole page must hide its neighbours. */
    val aspect: Double = 0.0,
) {
    val frames = pages.map { it.paperRect(doc) }
    init { require(frames.all { it.w.isFinite() && it.h.isFinite() && it.w > 0 && it.h > 0 }) }
    private val sideways = rotation == 90 || rotation == 270
    private val sizes = frames.map { if (sideways) Pt(it.h, it.w) else Pt(it.w, it.h) }
    val gap = Space.s24.value.toDouble()
    val rows = mode.rows(pages.size)
    /** Between the two sheets of a pair. */
    private val fold = Space.s8.value.toDouble()
    private val rowWidths = rows.map { row -> row.sumOf { sizes[it].x } + (row.last - row.first) * fold }
    /** The width a fit to width shows: the widest row with its margins. */
    val fitWidth = rowWidths.max() + 2 * gap
    private val tallest = sizes.maxOf { it.y } + 2 * gap
    private val pitch = maxOf(fitWidth, tallest * aspect)
    /** Each sheet as it lies on screen, before the view's rotation is taken out. */
    val shown: List<Rect> = buildList {
        var top = gap
        rows.forEachIndexed { at, row ->
            val tall = row.maxOf { sizes[it].y }
            // A cover lies on the right, where the first page of a closed book would.
            val cover = mode == ViewingMode.COVER && at == 0 && rows.size > 1
            val edge = if (cover) fitWidth - gap - rowWidths[0] else (fitWidth - rowWidths[at]) / 2
            var left = if (vertical) edge else at * pitch + (pitch - fitWidth) / 2 + edge
            for (index in row) {
                val size = sizes[index]
                val y = if (vertical) top + (tall - size.y) / 2 else (tallest - size.y) / 2
                add(Rect(left, y, size.x, size.y))
                left += size.x + fold
            }
            top += tall + gap
        }
    }
    private val shownWidth = if (vertical) fitWidth else pitch * rows.size
    private val shownHeight = if (vertical) shown.maxOf { it.bottom } + gap else tallest
    val width = if (sideways) shownHeight else shownWidth
    val height = if (sideways) shownWidth else shownHeight
    val places = shown.map(::toView)

    /** A screen rect in the view's own space, and back. */
    fun toView(r: Rect): Rect = when (rotation) {
        90 -> Rect(r.y, shownWidth - r.right, r.h, r.w)
        180 -> Rect(shownWidth - r.right, shownHeight - r.bottom, r.w, r.h)
        270 -> Rect(shownHeight - r.bottom, r.x, r.h, r.w)
        else -> r
    }

    fun toShown(r: Rect): Rect = when (rotation) {
        90 -> Rect(shownWidth - r.bottom, r.x, r.h, r.w)
        180 -> Rect(shownWidth - r.right, shownHeight - r.bottom, r.w, r.h)
        270 -> Rect(r.y, shownHeight - r.right, r.h, r.w)
        else -> r
    }

    fun rowOf(index: Int): Int = rows.indexOfFirst { index in it }.coerceAtLeast(0)

    /** The paper the row holding page [index] covers, as shown. */
    fun shownRow(index: Int): Rect = rows[rowOf(index)].map(shown::get).reduce(Rect::union)

    /** The page being read when the middle of the window is at [middle], as shown. */
    fun readAt(middle: Pt): Int =
        (if (vertical) shown.indexOfFirst { it.bottom >= middle.y }
        else rows[(middle.x / pitch).toInt().coerceIn(rows.indices)].first).let { if (it in shown.indices) it else shown.lastIndex }

    /**
     * Where a [w] by [h] window rests over row [row] side by side: at [x] as near as the row allows,
     * centred when the row is narrower than the window.
     */
    fun restX(row: Int, x: Double, w: Double): Double {
        val area = rows[row.coerceIn(rows.indices)].map(shown::get).reduce(Rect::union)
        val low = area.left - gap
        val high = area.right + gap - w
        return if (high <= low) area.centerX - w / 2 else x.coerceIn(low, high)
    }
}
