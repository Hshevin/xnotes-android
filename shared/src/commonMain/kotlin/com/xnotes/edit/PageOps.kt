package com.xnotes.edit

import com.xnotes.core.audio.RecordingIds
import com.xnotes.core.history.*
import com.xnotes.core.model.*
import com.xnotes.core.pal.AssetFile
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.core.text.FlowMerge
import com.xnotes.core.util.DocumentKind
import com.xnotes.format.BundleIdentity

/** Applied page commands, ready to push to History. Indices refer to the order before the edit. */
object PageOps {
    /** Consumes freshly decoded notes. The PDF joiner returns the new original and the first appended index. */
    fun merge(
        notes: List<Document>, measurer: TextMeasurer, created: Long, checkActive: () -> Unit,
        join: (AssetFile?, AssetFile, List<Int>) -> Pair<AssetFile, Int>,
    ): Document {
        require(notes.size >= 2)
        val merged = notes.first()
        for (doc in notes.drop(1)) {
            checkActive()
            val cargo = PageCargo.pack(doc, doc.pages.indices.toList(), measurer)
            val base = if (cargo.pdfIndices.isEmpty()) null else {
                val (file, first) = join(merged.pdfFile, requireNotNull(doc.pdfFile), cargo.pdfIndices)
                merged.pdfFile = file
                first
            }
            checkActive()
            val offset = merged.pages.size
            val pages = cargo.unpack(merged, base, measurer)
            val items = pages.flatMap { it.items }
            if (items.any { it.group != null }) Groups.refresh(items, merged.pages.flatMap { it.items })
            for (page in pages) page.keepDefaults(merged)
            merged.pages.addAll(pages)
            merged.addBookmarks(offset, cargo.bookmarks)
            val start = if (doc.pages.size > 1 && doc.pages.first().cover) 1 else 0
            for (para in doc.flow.paragraphs.drop(1)) para.breakToPage?.let { para.breakToPage = offset + it }
            FlowMerge.append(merged.flow, doc.flow, offset + start)
        }
        checkActive()
        merged.path = null
        merged.displayName = null
        merged.created = created
        if (!merged.hasReferenceAnchors && notes.any { it.hasReferenceAnchors }) merged.enableReferenceAnchors()
        PageReferenceCopy.prepare(merged).adopt(merged)
        merged.identity = BundleIdentity(merged.identity.documentId)
        return merged
    }

    /** A missing source override must not pick up the first note's custom paper or margins. */
    private fun Page.keepDefaults(target: Document) {
        val paper = style.pageColor ?: Rgba(255, 255, 255)
        if (style.pageColor == null && target.style.pageColor != null) style = style.copy(pageColor = paper)
        if (style.template == target.style.template && PageTemplates.isBuiltIn(style.template)) {
            style = style.copy(
                patternColor = style.patternColor ?: target.style.patternColor?.let { PageStyle.DEFAULT_PATTERN_COLOR },
                spacing = style.spacing ?: target.style.spacing?.let { PageStyle.DEFAULT_SPACING },
            )
        }
        if (!target.margins.isEmpty) margins = margins.copy(
            left = margins.left ?: target.margins.left?.let { 0.0 },
            right = margins.right ?: target.margins.right?.let { 0.0 },
            top = margins.top ?: target.margins.top?.let { 0.0 },
            bottom = margins.bottom ?: target.margins.bottom?.let { 0.0 },
            color = margins.color ?: target.margins.color?.let { paper },
        )
    }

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
        doc.addBookmarks(at, marks)
        doc.dirty = true
        return command
    }

    private fun Document.addBookmarks(at: Int, marks: List<Bookmark>) {
        for (mark in marks) bookmarks.add(Bookmark(at + mark.page, mark.label))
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
