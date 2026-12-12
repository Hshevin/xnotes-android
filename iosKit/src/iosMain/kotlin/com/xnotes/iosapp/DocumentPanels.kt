package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.history.Command
import com.xnotes.core.history.CompositeCommand
import com.xnotes.core.history.EditLayers
import com.xnotes.core.history.ReshapePages
import com.xnotes.core.infinite.CanvasBackground
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.Waypoint
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.model.*
import com.xnotes.edit.PageOps
import com.xnotes.map.MapStateCommand
import com.xnotes.map.rootsOnLayer
import com.xnotes.map.withoutSubtrees
import com.xnotes.platform.ios.CgTextMeasurer

/** The side panel's tabs, in order. A canvas has only its layers. */
internal enum class Panel { PAGES, CONTENTS, BOOKMARKS, ANNOTATIONS, LAYERS }

internal class ReshapeDocumentMargins(
    private val doc: Document,
    private val before: PageMargins,
    private val after: PageMargins,
) : Command {
    override fun redo() { doc.margins = after }
    override fun undo() { doc.margins = before }
    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> = emptyList()
    override fun reshaped(): List<Page> = doc.pages.toList()
}

internal class SetBodyStartPageCommand(
    private val doc: Document,
    private val before: Int?,
    private val after: Int?,
) : Command {
    override fun redo() { doc.bodyStartPage = after }
    override fun undo() { doc.bodyStartPage = before }
    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> = emptyList()
}

internal class SetDocumentStyleCommand(
    private val doc: Document,
    private val before: PageStyle,
    private val after: PageStyle,
) : Command {
    override fun redo() { doc.style = after }
    override fun undo() { doc.style = before }
    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> = emptyList()
    override fun reshaped(): List<Page> = doc.pages.toList()
}

internal class SetPageStyleCommand(
    private val page: Page,
    private val before: PageStyle,
    private val after: PageStyle,
) : Command {
    override fun redo() { page.style = after }
    override fun undo() { page.style = before }
    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> = emptyList()
    override fun reshaped(): List<Page> = listOf(page)
}

internal class SetCanvasBackgroundCommand(
    private val doc: InfiniteDocument,
    private val before: CanvasBackground,
    private val after: CanvasBackground,
) : Command {
    override fun redo() { doc.background = after }
    override fun undo() { doc.background = before }
    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> = emptyList()
}

internal class DocumentPanels(private val editor: InkEditor) {
    private val doc get() = editor.session.note
    private val canvas get() = editor.session.canvas
    var shown by mutableStateOf<Panel?>(null)
    private var last = Panel.PAGES

    fun tabs(): List<Panel> = if (doc == null) listOf(Panel.LAYERS) else Panel.entries.filter {
        when (it) {
            Panel.CONTENTS, Panel.ANNOTATIONS -> editor.hasPdf
            Panel.LAYERS -> !editor.effectiveReadOnly
            else -> true
        }
    }

    /** The sidebar button: shut the panel, or bring it back on the tab it was left on. */
    fun toggle() {
        val now = shown
        if (now != null) last = now
        shown = if (now != null) null else tabs().let { if (last in it) last else it.first() }
    }

    var page by mutableStateOf(doc?.pages?.firstOrNull())
    var scrollTo: ((Page) -> Unit)? = null
    var layerPreview by mutableStateOf(LayerPreviewMode.CONTENT)
    val layers get() = page?.layers ?: checkNotNull(canvas).layers

    fun focus(target: Page) {
        if (doc?.pages?.contains(target) != true || !editor.preparePanelChange()) return
        showPage(target)
    }

    private fun showPage(target: Page) { page = target; scrollTo?.invoke(target) }

    fun toggleBookmark(target: Page) {
        val note = doc ?: return
        val index = note.pages.indexOf(target)
        if (index < 0) return
        if (note.bookmarks.any { it.page == index }) editBookmarks { removeAll { it.page == index } }
        else {
            val numbering = PageNumbering(note.pages.size, note.bodyStartPage ?: 0)
            val label = text("page_label") + " " + numbering.displayLabel(index, AppPreferences.preferBodyPageNumbers)
            editBookmarks { add(Bookmark(index, label)) }
        }
    }

    fun updateBookmark(mark: Bookmark, label: String?) {
        val index = doc?.bookmarks?.indexOfFirst { it === mark } ?: return
        if (index < 0 || label != null && (label.isBlank() || mark.label == label.trim())) return
        editBookmarks {
            if (label == null) removeAt(index) else set(index, mark.copy(label = label.trim()))
        }
    }

    private fun editBookmarks(change: MutableList<Bookmark>.() -> Unit) {
        val marks = doc?.bookmarks ?: return
        editor.editPanel {
            // Keep the actual bookmark objects. Page history also owns and moves these references.
            val before = marks.toList()
            marks.change()
            val after = marks.toList()
            object : Command {
                override fun undo() { marks.clear(); marks.addAll(before) }
                override fun redo() { marks.clear(); marks.addAll(after) }
            }
        }
    }

    fun add(copy: Boolean, after: Page? = page) {
        val note = doc ?: return
        val index = note.pages.indexOf(after)
        if (index < 0) return
        val added = editor.editPanel { if (copy) PageOps.duplicate(note, index, CgTextMeasurer) else PageOps.addAfter(note, index) }
        if (added) showPage(note.pages[index + 1])
    }

    fun deletePage(target: Page) {
        val note = doc ?: return
        val index = note.pages.indexOf(target)
        if (index < 0 || note.pages.size == 1) return
        if (editor.editPanel { PageOps.delete(note, index) }) showPage(note.pages[index.coerceAtMost(note.pages.lastIndex)])
    }

    fun movePage(from: Page, to: Page) {
        val note = doc ?: return
        if (from === to || from !in note.pages || to !in note.pages) return
        if (editor.editPanel { PageOps.move(note, note.pages.indexOf(from), note.pages.indexOf(to)) }) showPage(from)
    }

    fun turnPage(turns: Int, of: Page? = page) {
        val note = doc ?: return
        val q = PageTurn.normalize(turns)
        if (q == 0) return
        val target = of?.takeIf(note.pages::contains) ?: note.pages.firstOrNull() ?: return
        editor.editPanel {
            val before = PageShape.of(target)
            PageTurn.turn(target, note, q)
            ReshapePages(listOf(target), listOf(before), listOf(PageShape.of(target)))
        }
    }

    fun setMargins(allPages: Boolean, next: PageMargins) {
        val note = doc ?: return
        if (allPages) {
            val before = note.margins
            if (before == next) return
            editor.editPanel {
                note.margins = next
                ReshapeDocumentMargins(note, before, next)
            }
        } else {
            val target = page?.takeIf(note.pages::contains) ?: note.pages.firstOrNull() ?: return
            if (target.margins == next) return
            editor.editPanel {
                val before = PageShape.bare(target)
                target.margins = next
                ReshapePages(listOf(target), listOf(before), listOf(PageShape.bare(target)))
            }
        }
    }

    fun setBodyStartPage(index: Int?) {
        val note = doc ?: return
        val clean = index?.takeIf { it in note.pages.indices }
        val before = note.bodyStartPage
        if (before == clean) return
        editor.editPanel {
            note.bodyStartPage = clean
            SetBodyStartPageCommand(note, before, clean)
        }
    }

    fun setPageStyle(allPages: Boolean, mutate: (PageStyle) -> PageStyle) {
        val note = doc ?: return
        if (allPages) {
            val before = note.style
            val after = mutate(before)
            if (before == after) return
            editor.editPanel {
                note.style = after
                SetDocumentStyleCommand(note, before, after)
            }
        } else {
            val target = page?.takeIf(note.pages::contains) ?: note.pages.firstOrNull() ?: return
            val before = target.style
            val after = mutate(before)
            if (before == after) return
            editor.editPanel {
                target.style = after
                SetPageStyleCommand(target, before, after)
            }
        }
    }

    /** Put the template [key] on every page or the one in view; null there follows the note again. */
    fun pickTemplate(allPages: Boolean, key: String?, memory: TemplateMemory, catalog: TemplateCatalog) {
        val note = doc ?: return
        if (!runCatching { catalog.embed(note, key) }.getOrDefault(false)) { editor.notice = text("template_unavailable"); return }
        if (allPages) restyle(memory.pickForNote(note, key ?: PageTemplates.NONE))
        else {
            val target = page?.takeIf(note.pages::contains) ?: return
            setPageStyle(false) { memory.pickForPage(note, target, key) }
        }
    }

    fun resetStyle(memory: TemplateMemory) { doc?.let { restyle(memory.resetNote(it)) } }

    /** The note's style together with the pages that follow it, undone as one. */
    private fun restyle(change: TemplateMemory.NoteChange) {
        val note = doc ?: return
        val before = note.style
        val pages = change.pages.filter { (page, style) -> page.style != style }.map { (page, style) -> SetPageStyleCommand(page, page.style, style) }
        if (before == change.style && pages.isEmpty()) return
        editor.editPanel { CompositeCommand(listOf(SetDocumentStyleCommand(note, before, change.style)) + pages).also { it.redo() } }
    }

    /** Saved views are places, not content: changing them saves the canvas but is not undone. */
    fun changeViews(change: MutableList<Waypoint>.() -> Unit) {
        val views = canvas?.waypoints ?: return
        editor.editPanel { views.change(); null }
    }

    fun setCanvasBackground(mutate: (CanvasBackground) -> CanvasBackground) {
        val model = canvas ?: return
        val before = model.background
        val after = mutate(before)
        if (before == after) return
        editor.editPanel {
            model.background = after
            SetCanvasBackgroundCommand(model, before, after)
        }
    }

    fun selectLayer(id: String) {
        if (layers.activeId == id) return
        editor.editPanel { layers.select(id); null }
    }

    fun edit(change: () -> Unit) {
        val target = page
        if (target != null && doc?.pages?.contains(target) != true) return
        editor.editPanel {
            if (target != null) EditLayers.capture(target, change) else {
                val model = checkNotNull(canvas)
                val before = model.map.state
                val layersEdit = EditLayers.capture(model.layers, { model.items }, model::replaceAll, change)
                val after = model.map.state
                if (before === after) layersEdit else CompositeCommand(listOf(layersEdit, MapStateCommand(model.map, before, after)))
            }
        }
    }

    fun deleteLayer(id: String) {
        if (layers.entries.size <= 1 || layers.entries.none { it.id == id }) return
        edit {
            page?.items?.removeAll { (it.layerId ?: DrawingLayers.DEFAULT) == id }
            canvas?.let { model ->
                model.removeAll(model.items.filter { (it.layerId ?: DrawingLayers.DEFAULT) == id })
                val state = model.map.state
                val roots = state.rootsOnLayer(id, isDefault = id == DrawingLayers.DEFAULT)
                if (roots.isNotEmpty()) model.map.replace(state.withoutSubtrees(roots))
            }
            layers.delete(id)
        }
    }
}
