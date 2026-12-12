package com.xnotes.edit

import com.xnotes.core.audio.RecordingIds
import com.xnotes.core.history.*
import com.xnotes.core.model.*
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.core.util.DocumentKind

/** Applied page commands, ready to push to History. Indices refer to the order before the edit. */
object PageOps {
    fun indices(doc: Document, pages: List<Page>): List<Int> {
        val selected = pages.toHashSet()
        return doc.pages.indices.filter { doc.pages[it] in selected }
    }

    fun addAfter(doc: Document, index: Int): Command {
        val (w, h) = doc.blankPageSize(doc.pages[index])
        return insert(doc, index + 1, listOf(Page(w, h)))
    }

    fun cover(doc: Document, style: PageStyle): Page {
        val (w, h) = doc.pages.firstOrNull()?.let { it.width to it.height }
            ?: PageSize.A4.pixels(Orientation.PORTRAIT, doc.dpi)
        return Page(w, h, style = style, margins = PageMargins(0.0, 0.0, 0.0, 0.0)).also { it.cover = true }
    }

    fun duplicate(doc: Document, index: Int, measurer: TextMeasurer): Command =
        duplicate(doc, listOf(index), measurer)

    fun duplicate(doc: Document, indices: List<Int>, measurer: TextMeasurer): Command {
        val picked = indices.distinct().sorted()
        val copies = picked.map { doc.pages[it].deepCopy(measurer) }
        RecordingIds.adopt(copies.flatMap { it.items }, doc.pages.flatMap { it.items }, moves = true)
        return insert(doc, picked.last() + 1, copies)
    }

    fun insert(doc: Document, at: Int, pages: List<Page>, marks: List<Bookmark> = emptyList()): Command {
        require(at in 0..doc.pages.size && pages.isNotEmpty())
        if (pages.any { it.items.isNotEmpty() }) {
            val taken = doc.pages.flatMapTo(ArrayList()) { it.items }
            for (page in pages) {
                Groups.refresh(page.items, taken)
                taken.addAll(page.items)
            }
        }
        val command = CompositeCommand(pages.mapIndexed { i, page -> AddPage(doc, page, at + i) })
        command.redo()
        try { doc.prepareReferenceAnchors() } catch (failure: Exception) { command.undo(); throw failure }
        for (mark in marks) doc.bookmarks.add(Bookmark(at + mark.page, mark.label))
        doc.dirty = true
        return command
    }

    fun delete(doc: Document, index: Int): Command = delete(doc, listOf(index))

    fun delete(doc: Document, indices: List<Int>): Command {
        val targets = indices.distinct().sortedDescending()
        require(targets.isNotEmpty() && targets.size < doc.pages.size)
        return CompositeCommand(targets.map { DeletePage(doc, doc.pages[it], it) }).also { it.redo(); doc.dirty = true }
    }

    fun move(doc: Document, from: Int, to: Int): Command {
        require(from in doc.pages.indices && to in doc.pages.indices)
        val order = doc.pages.toMutableList().apply { add(to, removeAt(from)) }
        return MovePages(doc, doc.pages.toList(), order).also { it.redo(); doc.dirty = true }
    }

    fun move(doc: Document, moving: List<Page>, gap: Int): Command? {
        val before = doc.pages.toList()
        val cover = before.firstOrNull()?.takeIf { it.cover }
        val at = gap.coerceIn(if (cover != null) 1 else 0, before.size)
        val after = MovePages.order(before, moving.filterNot { it === cover }, at)
        if (before == after) return null
        return MovePages(doc, before, after).also { it.redo(); doc.dirty = true }
    }

    fun erase(pages: List<Page>): Command? {
        val removals = pages.flatMap { page -> page.items.map { page to it } }
        if (removals.isEmpty()) return null
        for (page in pages) page.items.clear()
        return EraseItems(removals)
    }

    fun turn(doc: Document, pages: List<Page>, turns: Int): Command {
        val before = pages.map(PageShape::of)
        for (page in pages) PageTurn.turn(page, doc, turns)
        return ReshapePages(pages, before, pages.map(PageShape::of))
    }

    fun resize(doc: Document, selected: List<Page>, choice: PageSizeChoice): ReshapePages? {
        val (w, h) = choice.pixels(doc.dpi)
        if (!w.isFinite() || !h.isFinite() || w <= 0 || h <= 0) return null
        val pages = selected.filter { it.pdfPage == null && (it.width != w || it.height != h || it.rooms.isNotEmpty()) }
        if (pages.isEmpty()) return null
        val before = pages.map(PageShape::of)
        for (page in pages) {
            page.width = w
            page.height = h
            page.rooms = emptyList()
        }
        return ReshapePages(pages, before, pages.map(PageShape::of))
    }

    fun pdfPages(sizes: List<Pair<Double, Double>?>, first: Int, dpi: Int, before: Page?): List<Page> {
        val pages = ArrayList<Page>(sizes.size)
        sizes.forEachIndexed { i, size ->
            if (size != null && size.first >= 1 && size.second >= 1) {
                pages.add(Page(size.first / 72.0 * dpi, size.second / 72.0 * dpi, pdfPage = first + i))
            } else {
                val (w, h) = (pages.lastOrNull() ?: before)?.let { it.width to it.height }
                    ?: PageSize.A4.pixels(Orientation.PORTRAIT, dpi)
                pages.add(Page(w, h))
            }
        }
        return pages
    }

    fun uniqueName(raw: String, kind: DocumentKind, takenLower: Set<String>, fallback: () -> String): String {
        val base = DocumentKind.stripSuffix(raw.trim()).trim().ifEmpty(fallback)
        var name = base + kind.suffix
        var n = 1
        while (name.lowercase() in takenLower) name = "${base}_${n++}${kind.suffix}"
        return name
    }

    fun extractName(
        indices: List<Int>, page: (Int) -> String, range: (Int, Int) -> String, count: (Int) -> String,
    ): String {
        val picked = indices.distinct().sorted()
        return when {
            picked.size == 1 -> page(picked.first() + 1)
            picked.isNotEmpty() && picked.last() - picked.first() == picked.size - 1 ->
                range(picked.first() + 1, picked.last() + 1)
            else -> count(picked.size)
        }
    }
}
