package com.xnotes.iosapp

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Document
import com.xnotes.core.model.Page
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.platform.ios.paperRect

internal class PagePlacement(doc: Document, val pages: List<Page> = doc.pages.toList(), val mode: ViewingMode = ViewingMode.SINGLE) {
    val frames = pages.map { it.paperRect(doc) }
    init { require(frames.all { it.w.isFinite() && it.h.isFinite() && it.w > 0 && it.h > 0 }) }
    val gap = Space.s24.value.toDouble()
    val rows = mode.rows(pages.size)
    /** Between the two sheets of a pair. */
    private val fold = Space.s8.value.toDouble()
    private val rowWidths = rows.map { row -> row.sumOf { frames[it].w } + (row.last - row.first) * fold }
    val width = rowWidths.max() + 2 * gap
    val places = buildList {
        var top = gap
        rows.forEachIndexed { at, row ->
            val tall = row.maxOf { frames[it].h }
            // A cover lies on the right, where the first page of a closed book would.
            var left = if (mode == ViewingMode.COVER && at == 0 && rows.size > 1) width - gap - rowWidths[0] else (width - rowWidths[at]) / 2
            for (index in row) {
                val frame = frames[index]
                add(Rect(left, top + (tall - frame.h) / 2, frame.w, frame.h))
                left += frame.w + fold
            }
            top += tall + gap
        }
    }
    val height = places.maxOf { it.bottom } + gap

    /** The paper the row holding page [index] covers. */
    fun row(index: Int): Rect = rows.first { index in it }.map(places::get).reduce(Rect::union)
}
