@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.displayRects
import com.xnotes.core.text.FlowPos
import com.xnotes.core.text.FlowRange
import com.xnotes.core.model.Document
import com.xnotes.core.model.PageNumbering
import com.xnotes.core.pdf.PageText
import com.xnotes.core.pdf.Outline
import com.xnotes.core.search.*
import com.xnotes.core.text.FlowFrame
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import platform.CoreGraphics.*
import kotlinx.cinterop.useContents
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSTimer
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue

/**
 * Manages full-text search across both PDF pages (via PDFium text) and flow/typed text in a
 * paged note, using the shared `:shared` [SearchSession] engine.
 */
internal class DocumentSearchController(
    private val editor: InkEditor,
) {
    var open by mutableStateOf(false); private set
    var queryText by mutableStateOf(""); private set
    var results by mutableStateOf<SearchResults?>(null); private set
    var currentIndex by mutableIntStateOf(0); private set
    var showList by mutableStateOf(false)
    var matchCase by mutableStateOf(false); private set
    var wholeWords by mutableStateOf(false); private set

    fun toggleMatchCase() { matchCase = !matchCase; again() }
    fun toggleWholeWords() { wholeWords = !wholeWords; again() }
    private fun again() { if (queryText.isNotBlank()) runSearch(queryText, now = true) }

    private var session: SearchSession? = null
    private var pdfTextProvider: ((Int) -> PageText?)? = null
    private var flowFrameProvider: (() -> FlowFrame?)? = null
    var onHighlightChanged: (() -> Unit)? = null

    val hitCount: Int get() = results?.count ?: 0
    val currentHit: SearchHit?
        get() = results?.let { r -> if (currentIndex in 0 until r.count) r.hit(currentIndex) else null }

    fun attachProviders(
        pdfText: ((Int) -> PageText?)?,
        flowFrame: (() -> FlowFrame?)?,
    ) {
        pdfTextProvider = pdfText
        flowFrameProvider = flowFrame
    }

    fun show() {
        if (editor.session.note == null) return
        open = true
        ensureSession()
        if (queryText.isNotBlank()) runSearch(queryText, now = true)
    }

    fun close() {
        open = false
        showList = false
        results = null
        currentIndex = 0
        session?.close()
        session = null
        onHighlightChanged?.invoke()
    }

    fun pagesChanged() {
        if (!open) return
        session?.close()
        session = null
        results = null
        currentIndex = 0
        if (queryText.isNotBlank()) runSearch(queryText, now = true)
        onHighlightChanged?.invoke()
    }

    fun updateQuery(next: String) {
        queryText = next
        if (next.isBlank()) {
            results = null
            currentIndex = 0
            session?.search(SearchQuery(""), currentPageIndex(), now = true)
            onHighlightChanged?.invoke()
            return
        }
        runSearch(next, now = false)
    }

    fun step(delta: Int) {
        val r = results ?: return
        if (r.count == 0) return
        currentIndex = ((currentIndex + delta) % r.count + r.count) % r.count
        jumpTo(r.hit(currentIndex))
    }

    fun selectHit(index: Int) {
        val r = results ?: return
        if (index !in 0 until r.count) return
        currentIndex = index
        showList = false
        jumpTo(r.hit(index))
    }

    fun rectsForHit(hit: SearchHit): List<Rect> {
        val doc = editor.session.note ?: return emptyList()
        val page = doc.pages.getOrNull(hit.page) ?: return emptyList()
        val target = hit.target
        if (target is SearchTarget.Flow) {
            val frame = flowFrameProvider?.invoke() ?: return emptyList()
            val range = FlowRange(FlowPos(target.para, hit.sourceStart), FlowPos(target.para, hit.sourceEnd))
            return frame.selectionRects(range).filter { it.first == hit.page }.map { it.second }
        }
        if (target is SearchTarget.Pdf) {
            val pt = pdfTextProvider?.invoke(hit.page) ?: return emptyList()
            val scale = doc.dpi / 72.0
            val out = mutableListOf<Rect>()
            val from = hit.sourceStart.coerceIn(0, pt.length)
            val to = hit.sourceEnd.coerceIn(from, pt.length)
            for (i in from until to) {
                if (!pt.hasBox(i)) continue
                val l = pt.left(i) * scale
                val t = pt.top(i) * scale
                val r = pt.right(i) * scale
                val b = pt.bottom(i) * scale
                out.addAll(page.displayRects(Rect(l, t, r - l, b - t)))
            }
            return out
        }
        if (target is SearchTarget.Box) {
            return listOf(target.item.bounds())
        }
        if (target is SearchTarget.Label) {
            val item = target.item as? com.xnotes.core.model.CanvasItem
            return listOfNotNull(item?.bounds())
        }
        return emptyList()
    }

    private fun jumpTo(hit: SearchHit) {
        val doc = editor.session.note ?: return
        val target = doc.pages.getOrNull(hit.page) ?: return
        editor.panels.focus(target)
        onHighlightChanged?.invoke()
    }

    private fun currentPageIndex(): Int {
        val doc = editor.session.note ?: return 0
        return editor.panels.page?.let(doc.pages::indexOf)?.takeIf { it >= 0 } ?: 0
    }

    private fun ensureSession(): SearchSession? {
        session?.let { return it }
        val doc = editor.session.note ?: return null
        val ui = IosSearchUiThread()
        val worker = SearchExecutor { task ->
            dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { task.run() }
        }
        val noteIndex = Outline.pageMap(doc.pages.map { it.pdfPage })
        val corpus = NoteSearchCorpus(
            doc = doc,
            flowFrame = { flowFrameProvider?.invoke() },
            readPdfText = { pdfIndex ->
                noteIndex[pdfIndex]?.let { pdfTextProvider?.invoke(it)?.let(SearchText::of) }
            },
        )
        return SearchSession(corpus, ui, worker).also { s ->
            s.onResults = { next ->
                val prev = currentHit
                results = next
                val total = next?.count ?: 0
                currentIndex = if (total == 0 || next == null) 0 else {
                    val kept = prev?.let(next::indexOf)?.takeIf { it >= 0 }
                    kept ?: next.firstFrom(currentPageIndex())?.takeIf { it >= 0 } ?: 0
                }
                if (total > 0 && prev == null && next != null) jumpTo(next.hit(currentIndex))
                onHighlightChanged?.invoke()
            }
            session = s
        }
    }

    private fun runSearch(raw: String, now: Boolean) {
        ensureSession()?.search(SearchQuery(raw, matchCase, wholeWords), currentPageIndex(), now = now)
    }

    fun drawHighlights(context: CGContextRef, space: InkSpace) {
        val r = results ?: return
        if (!open || r.count == 0) return
        val active = currentHit
        val doc = editor.session.note ?: return
        val clip = CGContextGetClipBoundingBox(context).useContents {
            Rect(space.origin.x + origin.x / space.zoom, space.origin.y + origin.y / space.zoom,
                size.width / space.zoom, size.height / space.zoom)
        }
        for (pageIndex in doc.pages.indices) {
            if (!space.hasPage(pageIndex) || space.paper(pageIndex)?.intersects(clip) == false) continue
            val pageHits = r.hitsOn(pageIndex)
            if (pageHits.isEmpty()) continue
            val ink = space.overlayInk(pageIndex)
            for (hit in pageHits) {
                val isActive = hit === active
                val boxes = rectsForHit(hit)
                for (box in boxes) {
                    val tl = (space.fromPage(pageIndex, box.topLeft) - space.origin) * space.zoom
                    val rect = CGRectMake(tl.x, tl.y, box.w * space.zoom, box.h * space.zoom)
                    CGContextSetRGBFillColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, if (isActive) 0.34 else 0.16)
                    CGContextFillRect(context, rect)
                    if (isActive) {
                        CGContextSetRGBStrokeColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 0.85)
                        CGContextStrokeRectWithWidth(context, rect, 1.5)
                    }
                }
            }
        }
    }
}

private class IosSearchUiThread : UiThread {
    private val timers = mutableMapOf<SearchRunnable, NSTimer>()

    override fun post(r: SearchRunnable) {
        NSOperationQueue.mainQueue.addOperationWithBlock { r.run() }
    }

    override fun postDelayed(r: SearchRunnable, delayMs: Long) {
        cancel(r)
        val timer = NSTimer.scheduledTimerWithTimeInterval(delayMs / 1000.0, repeats = false) {
            timers.remove(r)
            r.run()
        }
        timers[r] = timer
    }

    override fun cancel(r: SearchRunnable) {
        timers.remove(r)?.invalidate()
    }
}

private class NoteSearchCorpus(
    private val doc: Document,
    private val flowFrame: () -> FlowFrame?,
    private val readPdfText: (Int) -> SearchText?,
) : SearchCorpus {
    override fun pdfPages(): IntArray = IntArray(doc.pages.size) { doc.pages[it].pdfPage ?: -1 }

    override fun typedTexts(): List<TypedText> = TypedTexts.of(doc.pages, doc.flow, flowFrame())

    override fun pdfText(index: Int): SearchText? = readPdfText(index)
}

/** Monochrome search bar shown under the toolbar (or floating in reading mode). */
@Composable
internal fun DocumentSearchBar(
    editor: InkEditor,
    palette: ToolbarPalette,
) {
    val search = editor.search
    if (!search.open) return
    val doc = editor.session.note ?: return
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val shape = RoundedCornerShape(MenuSize.corner)
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val res = search.results
    val total = res?.count ?: 0
    val numbering = PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset

    Column(
        Modifier.fillMaxWidth().padding(horizontal = Space.s12, vertical = Space.s4),
    ) {
        Row(
            Modifier.fillMaxWidth().clip(shape).background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(horizontal = Space.s8, vertical = Space.s4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s4),
        ) {
            Image(XnotesIcons.search, null, Modifier.padding(start = Space.s4).size(ToolbarSize.icon), colorFilter = ColorFilter.tint(palette.secondary))
            Box(Modifier.weight(1f).padding(horizontal = Space.s8), contentAlignment = Alignment.CenterStart) {
                if (search.queryText.isEmpty()) {
                    BasicText(text("search_in_doc_placeholder"), style = style.copy(color = palette.secondary))
                }
                BasicTextField(
                    value = search.queryText,
                    onValueChange = search::updateQuery,
                    singleLine = true,
                    textStyle = style,
                    cursorBrush = SolidColor(palette.text),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
            val statusText = when {
                search.queryText.isBlank() -> ""
                total == 0 -> text("search_no_matches")
                else -> "${search.currentIndex + 1} / $total"
            }
            if (statusText.isNotEmpty()) {
                Box(
                    Modifier.heightIn(min = MinTouchTarget)
                        .clickable(enabled = total > 0, role = Role.Button) { search.showList = !search.showList }
                        .padding(horizontal = Space.s8),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(statusText, style = style.copy(color = palette.secondary, fontSize = TextSize.body))
                }
            }
            SearchToggle("Aa", text("match_case"), search.matchCase, palette, search::toggleMatchCase)
            SearchToggle("W", text("whole_words"), search.wholeWords, palette, search::toggleWholeWords)
            SearchNavButton(XnotesIcons.chevronUp, text("previous"), total > 0, palette) { search.step(-1) }
            SearchNavButton(XnotesIcons.chevronDown, text("next"), total > 0, palette) { search.step(1) }
            SearchNavButton(XnotesIcons.close, text("close"), true, palette) { search.close() }
        }
        if (search.showList && res != null && total > 0) {
            LazyColumn(
                Modifier.fillMaxWidth().padding(top = Space.s4).heightIn(max = 220.dp)
                    .clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape),
            ) {
                items(total) { idx ->
                    val hit = res.hit(idx)
                    val chosen = idx == search.currentIndex
                    val pageLabel = numbering.displayLabel(hit.page, byBody)
                    val snippet = remember(hit) { SearchSnippet.of(hit) }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
                            .background(if (chosen) palette.selectionBackground else palette.menu)
                            .clickable(role = Role.Button) { search.selectHit(idx) }
                            .padding(horizontal = Space.s12, vertical = Space.s8),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s12),
                    ) {
                        BasicText(
                            pageLabel,
                            style = style.copy(
                                color = if (chosen) palette.selectionForeground else palette.secondary,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        BasicText(
                            snippet.text,
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = style.copy(color = if (chosen) palette.selectionForeground else palette.text),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchToggle(mark: String, label: String, on: Boolean, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(
        Modifier.size(MinTouchTarget).clickable(role = Role.Switch, onClick = onClick)
            .semantics { contentDescription = label; selected = on },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(Space.s32).clip(RoundedCornerShape(Space.s8)).background(if (on) palette.selectionBackground else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(mark, style = TextStyle(color = if (on) palette.selectionForeground else palette.secondary, fontSize = TextSize.body, fontWeight = FontWeight.Medium))
        }
    }
}

@Composable
private fun SearchNavButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(
        Modifier.size(MinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(icon, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(if (enabled) palette.text else palette.disabled))
    }
}
