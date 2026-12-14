@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.AddMarkups
import com.xnotes.core.history.Command
import com.xnotes.core.history.CompositeCommand
import com.xnotes.core.history.RemoveMarkup
import com.xnotes.core.history.ReplaceMarkup
import com.xnotes.core.model.*
import com.xnotes.core.pdf.*
import com.xnotes.core.room.RoomCut
import com.xnotes.core.tools.MarkupMode
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.addressOf
import platform.CoreGraphics.*
import platform.Foundation.NSDate
import platform.Foundation.NSURL
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplication
import platform.UIKit.UIPasteboard
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class SelectedMarkup(val pageIndex: Int, val markup: TextMarkup)

/**
 * Interactive PDF text selection, markup creation/editing, comment bubbles, and link jumps
 * for [PagedView]. Works alongside [InsertSpaceController] without touching ink capture.
 */
internal class PdfPageController(
    private val editor: InkEditor,
    private val space: InkSpace,
    private val painter: PageImages,
    private val redraw: () -> Unit,
) {
    private val doc get() = checkNotNull(editor.session.note)
    var settledSelection by mutableStateOf<TextSelection?>(null); private set
    var liveSelection by mutableStateOf<TextSelection?>(null); private set
    var selectedMarkup by mutableStateOf<SelectedMarkup?>(null); private set
    var editingNoteFor by mutableStateOf<SelectedMarkup?>(null)
    var peekingNote by mutableStateOf<SelectedMarkup?>(null)
    var anchor by mutableStateOf<Rect?>(null); private set

    private var downView: Pt? = null
    private var anchorTextPos: TextPos? = null
    private var draggingHandle = false
    private var moved = false
    val tracking get() = downView != null

    val hasVisibleChrome: Boolean
        get() = liveSelection != null || settledSelection != null || selectedMarkup != null ||
            doc.pages.any { page -> page.markups.any { !it.note.isNullOrBlank() } }

    fun clear() {
        cancel()
        settledSelection = null
        selectedMarkup = null
        peekingNote = null
        anchor = null
        redraw()
    }

    fun refreshModels() {
        selectedMarkup?.let { sel ->
            val page = doc.pages.getOrNull(sel.pageIndex)
            val current = page?.markups?.firstOrNull { it.id == sel.markup.id }
            selectedMarkup = if (page != null && current != null) SelectedMarkup(sel.pageIndex, current) else null
        }
        peekingNote?.let { peek ->
            val page = doc.pages.getOrNull(peek.pageIndex)
            val current = page?.markups?.firstOrNull { it.id == peek.markup.id && !it.note.isNullOrBlank() }
            peekingNote = if (page != null && current != null) SelectedMarkup(peek.pageIndex, current) else null
        }
    }

    private fun viewPt(content: Pt): Pt = Pt((content.x - space.origin.x) * space.zoom, (content.y - space.origin.y) * space.zoom)

    private fun pdfPtsAt(content: Pt, clampRoom: Boolean): Pair<Int, Pt>? {
        val pageIndex = space.pageAt(content) ?: nearestPdfPage(content) ?: return null
        val page = doc.pages.getOrNull(pageIndex) ?: return null
        if (page.pdfPage == null) return null
        val local = space.toPage(pageIndex, content)
        val source = page.sourcePoint(local, clamp = clampRoom) ?: return null
        val toPts = 72.0 / doc.dpi
        return pageIndex to Pt(source.x * toPts, source.y * toPts)
    }

    private fun nearestPdfPage(content: Pt): Int? {
        var best: Int? = null
        var bestDist = Double.MAX_VALUE
        for (i in doc.pages.indices) {
            if (doc.pages[i].pdfPage == null) continue
            val paper = space.paper(i) ?: continue
            val d = paper.distanceTo(content)
            if (d < bestDist) { bestDist = d; best = i }
        }
        return best
    }

    private fun noteTipView(pageIndex: Int, page: Page, markup: TextMarkup): Pt? {
        if (markup.note.isNullOrBlank()) return null
        val shown = page.displayMarkup(markup, doc.dpi / 72.0)
        val q = shown.quads.firstOrNull() ?: return null
        val pxPerPt = doc.dpi / 72.0
        val cornerLocal = MarkupPainter.corners(q)[0].let { Pt(it.x * pxPerPt, it.y * pxPerPt) }
        val cornerView = viewPt(space.fromPage(pageIndex, cornerLocal))
        return NoteIcon.tipFor(cornerView, 1.0)
    }

    private fun hitNoteIcon(content: Pt): SelectedMarkup? {
        val v = viewPt(content)
        for ((pageIndex, page) in doc.pages.withIndex()) {
            val paper = space.paper(pageIndex) ?: continue
            if (paper.distanceTo(content) * space.zoom > 48.0) continue
            for (m in page.markups.asReversed()) {
                val tip = noteTipView(pageIndex, page, m) ?: continue
                if (NoteIcon.target(tip, 1.0).contains(v)) return SelectedMarkup(pageIndex, m)
            }
        }
        return null
    }

    private fun hitSelectionHandle(content: Pt): TextPos? {
        val sel = settledSelection ?: return null
        val v = viewPt(content)
        val startHandle = caretHandleView(sel.start.page, painter.pageText(sel.start.page)?.let(sel::startCaret), atEnd = false)
        val endHandle = caretHandleView(sel.end.page, painter.pageText(sel.end.page)?.let(sel::endCaret), atEnd = true)
        val hitR = MinTouchTarget.value / 2.0
        val dStart = startHandle?.distanceTo(v) ?: Double.MAX_VALUE
        val dEnd = endHandle?.distanceTo(v) ?: Double.MAX_VALUE
        return when {
            dStart <= hitR && dStart <= dEnd -> sel.end // anchor opposite end!
            dEnd <= hitR -> sel.start
            else -> null
        }
    }

    private fun caretHandleView(pageIndex: Int, caret: TextCaret?, atEnd: Boolean): Pt? {
        if (caret == null) return null
        val page = doc.pages.getOrNull(pageIndex) ?: return null
        val pxPerPt = doc.dpi / 72.0
        val foot = page.displayPoint(Pt(caret.bottomX * pxPerPt, caret.bottomY * pxPerPt))
        val v = viewPt(space.fromPage(pageIndex, foot))
        return Pt(v.x, v.y + if (atEnd) 8.0 else -8.0)
    }

    private fun slopPts(): Float = ((14.0 / space.zoom) * (72.0 / doc.dpi)).toFloat().coerceAtLeast(3f)

    private fun linkAt(pageIndex: Int, pt: Pt): Pair<Int?, String?>? {
        val slop = slopPts()
        for (link in painter.pageLinks(pageIndex)) {
            if (pt.x >= link.left - slop && pt.x <= link.right + slop && pt.y >= link.top - slop && pt.y <= link.bottom + slop) {
                return (link.destPage.takeIf { it >= 0 }) to link.uri
            }
        }
        val text = painter.pageText(pageIndex) ?: return null
        val found = PageLinks.at(text, pt.x.toFloat(), pt.y.toFloat(), slop) ?: return null
        return null to found.uri
    }

    fun linkForSelection(sel: TextSelection): Pair<Int?, String?>? {
        for (page in sel.start.page..sel.end.page) {
            val text = painter.pageText(page) ?: continue
            val range = sel.rangeOn(page, text)
            if (range.isEmpty()) continue
            val found = PageLinks.find(text).firstOrNull { it.start < range.last + 1 && it.end > range.first }
            if (found != null) return null to found.uri
            val quads = sel.quads(page, text)
            for (link in painter.pageLinks(page)) {
                if (quads.any { q -> q.right > link.left && q.left < link.right && q.bottom > link.top && q.top < link.bottom }) {
                    return (link.destPage.takeIf { it >= 0 }) to link.uri
                }
            }
        }
        return null
    }

    fun linkForMarkup(target: SelectedMarkup): Pair<Int?, String?>? {
        val quads = target.markup.quads
        for (link in painter.pageLinks(target.pageIndex)) {
            if (quads.any { q -> q.right > link.left && q.left < link.right && q.bottom > link.top && q.top < link.bottom }) {
                return (link.destPage.takeIf { it >= 0 }) to link.uri
            }
        }
        val text = painter.pageText(target.pageIndex) ?: return null
        for (q in quads) {
            val midX = (q.left + q.right) / 2f
            val midY = (q.top + q.bottom) / 2f
            PageLinks.at(text, midX, midY, 2f)?.let { return null to it.uri }
        }
        return null
    }

    fun followLink(target: Pair<Int?, String?>): Boolean {
        val (destPdfPage, uri) = target
        if (destPdfPage != null) {
            val destNotePage = doc.pages.firstOrNull { it.pdfPage == destPdfPage } ?: return false
            editor.panels.focus(destNotePage)
            return true
        }
        val raw = uri?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val normalized = if (raw.startsWith("www.", ignoreCase = true)) "https://$raw" else raw
        val lower = normalized.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://") && !lower.startsWith("mailto:")) return false
        val nsUrl = NSURL.URLWithString(normalized) ?: return false
        UIApplication.sharedApplication.openURL(nsUrl, emptyMap<Any?, Any>(), null)
        return true
    }

    /** Handles a stationary tap in read-only mode or 1-finger navigation mode. Returns true if consumed. */
    fun handlePassiveTap(content: Pt): Boolean {
        hitNoteIcon(content)?.let { hit ->
            selectedMarkup = if (editor.effectiveReadOnly) null else hit
            peekingNote = hit
            settledSelection = null
            place()
            redraw()
            return true
        }
        if (peekingNote != null) {
            peekingNote = null
            redraw()
        }
        val (pageIndex, pt) = pdfPtsAt(content, clampRoom = false) ?: return false
        if (!editor.effectiveReadOnly && (editor.tool == Tool.MARKUP || editor.tool.selectsItems)) {
            val page = doc.pages[pageIndex]
            val hitMarkup = MarkupPainter.markupAt(page.markups, pt.x, pt.y, slopPts().toDouble())
            if (hitMarkup != null) {
                selectedMarkup = SelectedMarkup(pageIndex, hitMarkup)
                settledSelection = null
                place()
                redraw()
                return true
            }
        }
        val link = linkAt(pageIndex, pt)
        if (link != null && followLink(link)) return true
        return false
    }

    fun begin(content: Pt, abort: () -> Unit = ::cancel) {
        if (editor.active || tracking || editor.effectiveReadOnly) return
        peekingNote = null
        hitNoteIcon(content)?.let { hit ->
            selectedMarkup = hit
            settledSelection = null
            editingNoteFor = hit
            place()
            redraw()
            return
        }
        val handleAnchor = hitSelectionHandle(content)
        editor.begin(abort)
        downView = viewPt(content)
        moved = false
        if (handleAnchor != null) {
            draggingHandle = true
            anchorTextPos = handleAnchor
            liveSelection = settledSelection
            settledSelection = null
            place()
            redraw()
            return
        }
        draggingHandle = false
        anchorTextPos = pdfPtsAt(content, clampRoom = false)?.let { (pageIndex, pt) ->
            val text = painter.pageText(pageIndex) ?: return@let null
            val offset = TextHit.offsetAt(text, pt.x.toFloat(), pt.y.toFloat(), slopPts())
            if (offset >= 0) TextPos(pageIndex, offset) else null
        }
        redraw()
    }

    fun move(content: Pt) {
        val start = downView ?: return
        val nowView = viewPt(content)
        if (!moved && start.distanceTo(nowView) < 6.0) return
        moved = true
        val hit = pdfPtsAt(content, clampRoom = true) ?: return
        val text = painter.pageText(hit.first) ?: return
        val offset = TextHit.offsetAt(text, hit.second.x.toFloat(), hit.second.y.toFloat(), slopPts() * 2f, reach = 3f)
        if (offset < 0) return
        val currentPos = TextPos(hit.first, offset)
        val anchorPos = anchorTextPos ?: currentPos.also { anchorTextPos = it }
        val sel = TextSelection.between(anchorPos, currentPos)
        liveSelection = sel.takeUnless { it.isEmpty }
        redraw()
    }

    fun finish(content: Pt) {
        if (!tracking) return
        val wasDrag = moved || draggingHandle
        val dragged = liveSelection
        downView = null
        anchorTextPos = null
        draggingHandle = false
        moved = false
        liveSelection = null
        var command: Command? = null

        if (wasDrag) {
            if (dragged != null && !dragged.isEmpty) {
                val mode = editor.tools.markupMode
                val mType = mode.type
                if (mode == MarkupMode.SELECT || mType == null) {
                    settledSelection = dragged
                    selectedMarkup = null
                } else {
                    command = buildAddMarkups(dragged, mType, selectCreated = false)
                    settledSelection = null
                    selectedMarkup = null
                }
            }
        } else {
            val hit = pdfPtsAt(content, clampRoom = false)
            if (hit != null) {
                val (pageIndex, pt) = hit
                val page = doc.pages[pageIndex]
                val hitMark = MarkupPainter.markupAt(page.markups, pt.x, pt.y, slopPts().toDouble())
                when {
                    hitMark != null -> {
                        selectedMarkup = SelectedMarkup(pageIndex, hitMark)
                        settledSelection = null
                    }
                    linkAt(pageIndex, pt)?.let(::followLink) == true -> {
                        selectedMarkup = null
                        settledSelection = null
                    }
                    editor.tools.markupMode == MarkupMode.SELECT -> {
                        val text = painter.pageText(pageIndex)
                        val charIdx = if (text != null) TextHit.charAt(text, pt.x.toFloat(), pt.y.toFloat(), slopPts()) else -1
                        if (text != null && charIdx >= 0) {
                            val word = TextWords.wordAt(text, charIdx)
                            settledSelection = if (!word.isEmpty()) TextSelection(TextPos(pageIndex, word.first), TextPos(pageIndex, word.last + 1)) else null
                        } else {
                            settledSelection = null
                        }
                        selectedMarkup = null
                    }
                    else -> {
                        selectedMarkup = null
                        settledSelection = null
                    }
                }
            } else {
                selectedMarkup = null
                settledSelection = null
            }
        }
        editor.end(command, cancelled = false)
        place()
        redraw()
    }

    fun cancel() {
        val active = tracking
        downView = null
        anchorTextPos = null
        draggingHandle = false
        moved = false
        liveSelection = null
        if (active) editor.end(null, cancelled = true)
        place()
        redraw()
    }

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

    private fun buildAddMarkups(sel: TextSelection, type: MarkupType, selectCreated: Boolean): Command? {
        val ink = editor.tools.ink(editor.dark)
        val created = Markups.of(sel, painter::pageText, type, ink, editor.tools.markupIntensity, nowMs())
            .filter { (pageIdx, _) -> space.writable(pageIdx) }
        if (created.isEmpty()) return null
        val cmds = created.groupBy({ it.first }, { it.second }).map { (pageIdx, list) ->
            AddMarkups(doc.pages[pageIdx], list).also { it.redo() }
        }
        if (selectCreated) {
            val first = created.first()
            selectedMarkup = SelectedMarkup(first.first, first.second)
        }
        return cmds.singleOrNull() ?: CompositeCommand(cmds)
    }

    fun applySelectionAs(type: MarkupType) {
        val sel = settledSelection ?: return
        if (editor.active || editor.effectiveReadOnly) return
        val cmd = buildAddMarkups(sel, type, selectCreated = true) ?: return
        settledSelection = null
        editor.recordText(cmd)
        editor.invalidate?.invoke()
        place()
        redraw()
    }

    fun copySelection() { copySelectedText() }

    /** False when no PDF text is selected. */
    fun copySelectedText(): Boolean {
        val sel = settledSelection ?: return false
        val copied = sel.text(painter::pageText)
        if (copied.isNotEmpty()) UIPasteboard.generalPasteboard.string = copied
        settledSelection = null
        place()
        redraw()
        return true
    }

    fun recolorSelected(color: Rgba) {
        val current = selectedMarkup ?: return
        if (editor.active || editor.effectiveReadOnly || !space.writable(current.pageIndex)) return
        val opaque = color.withAlpha(255)
        if (current.markup.color == opaque) return
        replaceSelected(current.markup.copy(color = opaque, modified = nowMs()))
    }

    fun restyleSelected(type: MarkupType) {
        val current = selectedMarkup ?: return
        if (editor.active || editor.effectiveReadOnly || !space.writable(current.pageIndex)) return
        if (current.markup.type == type) return
        replaceSelected(current.markup.copy(type = type, modified = nowMs()))
    }

    fun saveNote(target: SelectedMarkup, noteText: String?) {
        if (editor.active || editor.effectiveReadOnly || !space.writable(target.pageIndex)) return
        val page = doc.pages.getOrNull(target.pageIndex) ?: return
        val live = page.markups.firstOrNull { it.id == target.markup.id } ?: return
        val cleaned = noteText?.trim()?.takeIf { it.isNotEmpty() }
        if (live.note == cleaned) return
        val next = live.copy(note = cleaned, modified = nowMs())
        val cmd = ReplaceMarkup(page, live, next).also { it.redo() }
        selectedMarkup = SelectedMarkup(target.pageIndex, next)
        editor.recordText(cmd)
        editor.invalidate?.invoke()
        place()
        redraw()
    }

    fun deleteSelected() {
        val current = selectedMarkup ?: return
        if (editor.active || editor.effectiveReadOnly || !space.writable(current.pageIndex)) return
        val page = doc.pages.getOrNull(current.pageIndex) ?: return
        val live = page.markups.firstOrNull { it.id == current.markup.id } ?: return
        val cmd = RemoveMarkup(page, live).also { it.redo() }
        selectedMarkup = null
        peekingNote = null
        editor.recordText(cmd)
        editor.invalidate?.invoke()
        place()
        redraw()
    }

    private fun replaceSelected(next: TextMarkup) {
        val current = selectedMarkup ?: return
        val page = doc.pages.getOrNull(current.pageIndex) ?: return
        val live = page.markups.firstOrNull { it.id == current.markup.id } ?: return
        val cmd = ReplaceMarkup(page, live, next).also { it.redo() }
        selectedMarkup = SelectedMarkup(current.pageIndex, next)
        editor.recordText(cmd)
        editor.invalidate?.invoke()
        place()
        redraw()
    }

    fun place() {
        if (tracking) {
            if (anchor != null) anchor = null
            return
        }
        val pxPerPt = doc.dpi / 72.0
        val contentBox: Rect? = when {
            peekingNote != null -> {
                val peek = peekingNote!!
                val page = doc.pages.getOrNull(peek.pageIndex)
                val tip = if (page != null) noteTipView(peek.pageIndex, page, peek.markup) else null
                if (tip != null) {
                    val b = NoteIcon.bounds(tip, 1.0)
                    anchor = b
                    return
                } else null
            }
            settledSelection != null -> {
                val sel = settledSelection!!
                (sel.start.page..sel.end.page).flatMap { p ->
                    val page = doc.pages.getOrNull(p) ?: return@flatMap emptyList()
                    val text = painter.pageText(p) ?: return@flatMap emptyList()
                    val off = space.fromPage(p, Pt.ZERO)
                    sel.quads(p, text).flatMap { q ->
                        page.displayRects(Rect.ltrb(q.left * pxPerPt, q.top * pxPerPt, q.right * pxPerPt, q.bottom * pxPerPt))
                            .map { it.translate(off.x, off.y) }
                    }
                }.reduceOrNull(Rect::union)
            }
            selectedMarkup != null -> {
                val sel = selectedMarkup!!
                val page = doc.pages.getOrNull(sel.pageIndex)
                if (page != null) {
                    val off = space.fromPage(sel.pageIndex, Pt.ZERO)
                    page.displayMarkup(sel.markup, pxPerPt).quads.map { q ->
                        Rect.ltrb(q.left * pxPerPt, q.top * pxPerPt, q.right * pxPerPt, q.bottom * pxPerPt).translate(off.x, off.y)
                    }.reduceOrNull(Rect::union)
                } else null
            }
            else -> null
        }
        val next = contentBox?.let { space.onScreen(Rect((it.x - space.origin.x) * space.zoom, (it.y - space.origin.y) * space.zoom, it.w * space.zoom, it.h * space.zoom)) }
        if (next != anchor) anchor = next
    }

    /** Paints screen-space NoteIcons + PDF selection/markup overlays. */
    fun paint(context: CGContextRef, viewport: Rect) {
        place()
        val pxPerPt = doc.dpi / 72.0

        // 1. Paint live or settled selection & selected markup frame in content space.
        val activeSel = liveSelection ?: settledSelection
        if (activeSel != null || selectedMarkup != null) {
            CGContextSaveGState(context)
            CGContextScaleCTM(context, space.zoom, space.zoom)
            CGContextTranslateCTM(context, -space.origin.x, -space.origin.y)

            if (activeSel != null) {
                val mode = if (liveSelection != null) editor.tools.markupMode else MarkupMode.SELECT
                val mType = mode.type
                val ink = editor.tools.ink(editor.dark)
                for (p in activeSel.start.page..activeSel.end.page) {
                    val paper = space.paper(p) ?: continue
                    if (!paper.intersects(viewport)) continue
                    val page = doc.pages[p]
                    val text = painter.pageText(p) ?: continue
                    val off = space.fromPage(p, Pt.ZERO)
                    val quads = activeSel.quads(p, text)
                    for (q in quads) {
                        val rects = page.displayRects(Rect.ltrb(q.left * pxPerPt, q.top * pxPerPt, q.right * pxPerPt, q.bottom * pxPerPt))
                        for (r in rects) {
                            val cr = CGRectMake(r.x + off.x, r.y + off.y, r.w, r.h)
                            if (mode == MarkupMode.SELECT || mType == null) {
                                val overlay = space.overlayInk(p)
                                CGContextSetRGBFillColor(context, overlay.r / 255.0, overlay.g / 255.0, overlay.b / 255.0, 0.22)
                                CGContextFillRect(context, cr)
                            } else if (mType == MarkupType.HIGHLIGHT) {
                                CGContextSetRGBFillColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, editor.tools.markupIntensity * 0.45)
                                CGContextFillRect(context, cr)
                            } else {
                                val dispQ = TextQuad((r.left / pxPerPt).toFloat(), (r.top / pxPerPt).toFloat(), (r.right / pxPerPt).toFloat(), (r.bottom / pxPerPt).toFloat(), q.quarter)
                                val (line, strokePt) = previewLineOf(mType, dispQ)
                                if (line.size >= 2) {
                                    CGContextSetRGBStrokeColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 1.0)
                                    CGContextSetLineWidth(context, strokePt * pxPerPt)
                                    CGContextBeginPath(context)
                                    CGContextMoveToPoint(context, line[0].x * pxPerPt + off.x, line[0].y * pxPerPt + off.y)
                                    for (k in 1 until line.size) CGContextAddLineToPoint(context, line[k].x * pxPerPt + off.x, line[k].y * pxPerPt + off.y)
                                    CGContextStrokePath(context)
                                }
                            }
                        }
                    }
                }
            }

            selectedMarkup?.let { sel ->
                val page = doc.pages.getOrNull(sel.pageIndex)
                val paper = space.paper(sel.pageIndex)
                if (page != null && paper != null && paper.intersects(viewport)) {
                    val off = space.fromPage(sel.pageIndex, Pt.ZERO)
                    val shown = page.displayMarkup(sel.markup, pxPerPt)
                    MarkupPainter.bounds(shown)?.let { bPts ->
                        val pad = 3.0 / space.zoom
                        val box = Rect.ltrb(bPts.left * pxPerPt + off.x - pad, bPts.top * pxPerPt + off.y - pad,
                            bPts.right * pxPerPt + off.x + pad, bPts.bottom * pxPerPt + off.y + pad)
                        val overlay = space.overlayInk(sel.pageIndex)
                        CGContextSetRGBStrokeColor(context, overlay.r / 255.0, overlay.g / 255.0, overlay.b / 255.0, 0.9)
                        CGContextSetLineWidth(context, 1.5 / space.zoom)
                        doubleArrayOf(4.0 / space.zoom, 3.0 / space.zoom).usePinned {
                            CGContextSetLineDash(context, 0.0, it.addressOf(0), 2u)
                        }
                        CGContextStrokeRect(context, CGRectMake(box.x, box.y, box.w, box.h))
                        CGContextSetLineDash(context, 0.0, null, 0u)
                    }
                }
            }
            CGContextRestoreGState(context)
        }

        // 2. Paint settled selection handles in view space (constant screen size).
        settledSelection?.let { sel ->
            drawCaretHandle(context, sel.start.page, painter.pageText(sel.start.page)?.let(sel::startCaret), atEnd = false)
            drawCaretHandle(context, sel.end.page, painter.pageText(sel.end.page)?.let(sel::endCaret), atEnd = true)
        }

        // 3. Paint NoteIcon speech bubbles in view space (constant screen size at any zoom).
        for ((pageIndex, page) in doc.pages.withIndex()) {
            val paper = space.paper(pageIndex) ?: continue
            if (!paper.intersects(viewport)) continue
            for (m in page.markups) {
                val tip = noteTipView(pageIndex, page, m) ?: continue
                val colors = NoteIcon.colorsOf(m.color)
                val outline = NoteIcon.outline(tip, 1.0)
                if (outline.size >= 3) {
                    CGContextBeginPath(context)
                    CGContextMoveToPoint(context, outline[0].x, outline[0].y)
                    for (i in 1 until outline.size) CGContextAddLineToPoint(context, outline[i].x, outline[i].y)
                    CGContextClosePath(context)
                    CGContextSetRGBFillColor(context, colors.fill.r / 255.0, colors.fill.g / 255.0, colors.fill.b / 255.0, 1.0)
                    CGContextFillPath(context)

                    CGContextBeginPath(context)
                    CGContextMoveToPoint(context, outline[0].x, outline[0].y)
                    for (i in 1 until outline.size) CGContextAddLineToPoint(context, outline[i].x, outline[i].y)
                    CGContextClosePath(context)
                    CGContextSetLineWidth(context, NoteIcon.EDGE_DP)
                    CGContextSetRGBStrokeColor(context, colors.edge.r / 255.0, colors.edge.g / 255.0, colors.edge.b / 255.0, 1.0)
                    CGContextStrokePath(context)

                    CGContextSetLineWidth(context, NoteIcon.LINE_DP)
                    CGContextSetLineCap(context, CGLineCap.kCGLineCapRound)
                    CGContextSetRGBStrokeColor(context, colors.lines.r / 255.0, colors.lines.g / 255.0, colors.lines.b / 255.0, 1.0)
                    for ((a, b) in NoteIcon.lines(tip, 1.0)) {
                        CGContextBeginPath(context)
                        CGContextMoveToPoint(context, a.x, a.y)
                        CGContextAddLineToPoint(context, b.x, b.y)
                        CGContextStrokePath(context)
                    }
                }
            }
        }
    }

    private fun drawCaretHandle(context: CGContextRef, pageIndex: Int, caret: TextCaret?, atEnd: Boolean) {
        if (caret == null) return
        val page = doc.pages.getOrNull(pageIndex) ?: return
        val pxPerPt = doc.dpi / 72.0
        val top = viewPt(space.fromPage(pageIndex, page.displayPoint(Pt(caret.topX * pxPerPt, caret.topY * pxPerPt))))
        val bot = viewPt(space.fromPage(pageIndex, page.displayPoint(Pt(caret.bottomX * pxPerPt, caret.bottomY * pxPerPt))))
        val ink = space.overlayInk(pageIndex)
        CGContextSetRGBStrokeColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 1.0)
        CGContextSetRGBFillColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 1.0)
        CGContextSetLineWidth(context, 2.0)
        CGContextBeginPath(context)
        CGContextMoveToPoint(context, top.x, top.y)
        CGContextAddLineToPoint(context, bot.x, bot.y)
        CGContextStrokePath(context)
        val knob = if (atEnd) Pt(bot.x, bot.y + 5.0) else Pt(top.x, top.y - 5.0)
        CGContextFillEllipseInRect(context, CGRectMake(knob.x - 5.0, knob.y - 5.0, 10.0, 10.0))
    }

    private fun previewLineOf(type: MarkupType, q: TextQuad): Pair<List<Pt>, Double> {
        val corners = MarkupPainter.corners(q)
        val topStart = corners[0]; val topEnd = corners[1]; val botStart = corners[2]
        val len = topStart.distanceTo(topEnd)
        val h = topStart.distanceTo(botStart)
        val w = max(h / 14.0, 0.5)
        fun at(u: Double, v: Double): Pt {
            val tu = if (len > 1e-6) u / len else 0.0
            val tv = if (h > 1e-6) v / h else 0.0
            return Pt(
                topStart.x + (topEnd.x - topStart.x) * tu + (botStart.x - topStart.x) * tv,
                topStart.y + (topEnd.y - topStart.y) * tu + (botStart.y - topStart.y) * tv,
            )
        }
        val pts = when (type) {
            MarkupType.UNDERLINE -> listOf(at(0.0, h - w), at(len, h - w))
            MarkupType.STRIKEOUT -> listOf(at(0.0, h / 2.0), at(len, h / 2.0))
            MarkupType.SQUIGGLY -> {
                val period = max(h / 3.5, 0.5)
                val amp = h / 12.0
                val mid = h - w / 2.0 - amp
                val steps = max(2, ceil(len / period * 8.0).toInt())
                List(steps + 1) { i ->
                    val u = len * i / steps
                    at(u, mid + amp * sin(2 * PI * u / period))
                }
            }
            MarkupType.HIGHLIGHT -> emptyList()
        }
        return pts to w
    }
}

/**
 * Interactive [Tool.INSERT_SPACE] controller for paged notes:
 * - Drag downward on a page to open room ([RoomCut.open]).
 * - Drag upward inside existing room (or tap its × button) to close room ([RoomCut.close]).
 */
internal class InsertSpaceController(
    private val editor: InkEditor,
    private val space: InkSpace,
    private val redraw: () -> Unit,
) {
    private val doc get() = checkNotNull(editor.session.note)
    private var pageIndex: Int = -1
    private var startLocal: Pt? = null
    private var currentLocal: Pt? = null
    private var closingRoom: Room? = null
    private var tappingCloseRoom: Room? = null
    val tracking get() = startLocal != null

    private fun closeButtonView(pageIdx: Int, room: Room): Rect? {
        val paper = space.paper(pageIdx) ?: return null
        val off = space.fromPage(pageIdx, Pt.ZERO)
        val centerContent = if (room.sideways) {
            Pt(off.x + room.at + room.size / 2.0, paper.top + 24.0 / space.zoom)
        } else {
            Pt(paper.right - 24.0 / space.zoom, off.y + room.at + room.size / 2.0)
        }
        val cx = (centerContent.x - space.origin.x) * space.zoom
        val cy = (centerContent.y - space.origin.y) * space.zoom
        val side = MinTouchTarget.value.toDouble()
        return Rect(cx - side / 2.0, cy - side / 2.0, side, side)
    }

    fun begin(content: Pt, abort: () -> Unit = ::cancel) {
        if (editor.active || tracking || editor.effectiveReadOnly) return
        val hitPage = space.pageAt(content) ?: return
        if (!space.writable(hitPage)) return
        val page = doc.pages[hitPage]
        val v = Pt((content.x - space.origin.x) * space.zoom, (content.y - space.origin.y) * space.zoom)
        val hitClose = page.rooms.firstOrNull { room -> closeButtonView(hitPage, room)?.contains(v) == true }
        editor.begin(abort)
        pageIndex = hitPage
        val local = space.toPage(hitPage, content)
        startLocal = local
        currentLocal = local
        tappingCloseRoom = hitClose
        closingRoom = if (hitClose != null) null else Rooms.at(page.rooms, local.y, sideways = false) ?: Rooms.at(page.rooms, local.x, sideways = true)
        redraw()
    }

    fun move(content: Pt) {
        if (!tracking || pageIndex !in doc.pages.indices) return
        val local = space.toPage(pageIndex, content)
        currentLocal = local
        if (tappingCloseRoom != null) {
            val v = Pt((content.x - space.origin.x) * space.zoom, (content.y - space.origin.y) * space.zoom)
            if (closeButtonView(pageIndex, tappingCloseRoom!!)?.contains(v) != true) tappingCloseRoom = null
        }
        redraw()
    }

    fun finish(content: Pt) {
        val start = startLocal ?: return
        val end = if (pageIndex in doc.pages.indices) space.toPage(pageIndex, content) else currentLocal ?: start
        val pIdx = pageIndex
        val closeBtnRoom = tappingCloseRoom
        val dragRoom = closingRoom
        pageIndex = -1; startLocal = null; currentLocal = null; closingRoom = null; tappingCloseRoom = null

        var cmd: Command? = null
        if (pIdx in doc.pages.indices && space.writable(pIdx)) {
            val page = doc.pages[pIdx]
            cmd = when {
                closeBtnRoom != null -> RoomCut.close(page, closeBtnRoom, closeBtnRoom.at, closeBtnRoom.end)
                dragRoom != null && !dragRoom.sideways && end.y < start.y - 4.0 / space.zoom ->
                    RoomCut.close(page, dragRoom, end.y, start.y)
                dragRoom != null && dragRoom.sideways && end.x < start.x - 4.0 / space.zoom ->
                    RoomCut.close(page, dragRoom, end.x, start.x)
                end.y > start.y + 4.0 / space.zoom -> {
                    val max = RoomCut.maxOpen(page, doc)
                    val amount = (end.y - start.y).coerceIn(0.0, max)
                    val at = start.y.coerceIn(0.0, page.height)
                    RoomCut.open(page, at, amount, editor.tools.insertSpaceColor)
                }
                else -> null
            }
        }
        editor.end(cmd, cancelled = false)
        redraw()
    }

    fun cancel() {
        val active = tracking
        pageIndex = -1; startLocal = null; currentLocal = null; closingRoom = null; tappingCloseRoom = null
        if (active) editor.end(null, cancelled = true)
        redraw()
    }

    fun paint(context: CGContextRef, viewport: Rect) {
        // 1. Existing room boundary lines in content space + live drag preview.
        CGContextSaveGState(context)
        CGContextScaleCTM(context, space.zoom, space.zoom)
        CGContextTranslateCTM(context, -space.origin.x, -space.origin.y)

        for ((idx, page) in doc.pages.withIndex()) {
            val paper = space.paper(idx) ?: continue
            if (!paper.intersects(viewport)) continue
            val off = space.fromPage(idx, Pt.ZERO)
            val ink = space.overlayInk(idx)
            doubleArrayOf(6.0 / space.zoom, 4.0 / space.zoom).usePinned { dash ->
                CGContextSetLineDash(context, 0.0, dash.addressOf(0), 2u)
            }
            CGContextSetLineWidth(context, 1.0 / space.zoom)
            CGContextSetRGBStrokeColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 0.55)
            for (r in page.rooms) {
                if (r.sideways) {
                    for (x in listOf(off.x + r.at, off.x + r.end)) {
                        CGContextBeginPath(context)
                        CGContextMoveToPoint(context, x, paper.top)
                        CGContextAddLineToPoint(context, x, paper.bottom)
                        CGContextStrokePath(context)
                    }
                } else {
                    for (y in listOf(off.y + r.at, off.y + r.end)) {
                        CGContextBeginPath(context)
                        CGContextMoveToPoint(context, paper.left, y)
                        CGContextAddLineToPoint(context, paper.right, y)
                        CGContextStrokePath(context)
                    }
                }
            }

            // Live preview on the active page.
            val start = startLocal
            val cur = currentLocal
            if (idx == pageIndex && start != null && cur != null && tappingCloseRoom == null) {
                val room = closingRoom
                CGContextSetLineDash(context, 0.0, null, 0u)
                if (room != null && ((!room.sideways && cur.y < start.y) || (room.sideways && cur.x < start.x))) {
                    val band = if (room.sideways) {
                        val a = maxOf(cur.x, room.at); val b = minOf(start.x, room.end)
                        CGRectMake(off.x + a, paper.top, (b - a).coerceAtLeast(0.0), paper.h)
                    } else {
                        val a = maxOf(cur.y, room.at); val b = minOf(start.y, room.end)
                        CGRectMake(paper.left, off.y + a, paper.w, (b - a).coerceAtLeast(0.0))
                    }
                    CGContextSetRGBFillColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 0.14)
                    CGContextFillRect(context, band)
                    CGContextSetLineWidth(context, 1.5 / space.zoom)
                    CGContextSetRGBStrokeColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 0.9)
                    CGContextStrokeRect(context, band)
                } else if (cur.y > start.y) {
                    val amount = (cur.y - start.y).coerceIn(0.0, RoomCut.maxOpen(page, doc))
                    val atY = off.y + start.y.coerceIn(0.0, page.height)
                    val band = CGRectMake(paper.left, atY, paper.w, amount)
                    CGContextSetRGBFillColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 0.10)
                    CGContextFillRect(context, band)
                    CGContextSetLineWidth(context, 1.5 / space.zoom)
                    CGContextSetRGBStrokeColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 0.9)
                    CGContextBeginPath(context)
                    CGContextMoveToPoint(context, paper.left, atY)
                    CGContextAddLineToPoint(context, paper.right, atY)
                    CGContextMoveToPoint(context, paper.left, atY + amount)
                    CGContextAddLineToPoint(context, paper.right, atY + amount)
                    CGContextStrokePath(context)
                }
            }
            CGContextSetLineDash(context, 0.0, null, 0u)
        }
        CGContextRestoreGState(context)

        // 2. Close (×) buttons in view space (24pt circle inside 48pt touch target).
        for ((idx, page) in doc.pages.withIndex()) {
            val paper = space.paper(idx) ?: continue
            if (!paper.intersects(viewport)) continue
            val ink = space.overlayInk(idx)
            val bg = if (ink == black) white else black
            for (r in page.rooms) {
                val target = closeButtonView(idx, r) ?: continue
                val cx = target.centerX; val cy = target.centerY; val rad = 12.0
                val circle = CGRectMake(cx - rad, cy - rad, rad * 2, rad * 2)
                CGContextSetRGBFillColor(context, bg.r / 255.0, bg.g / 255.0, bg.b / 255.0, 0.92)
                CGContextFillEllipseInRect(context, circle)
                CGContextSetLineWidth(context, 1.2)
                CGContextSetRGBStrokeColor(context, ink.r / 255.0, ink.g / 255.0, ink.b / 255.0, 0.85)
                CGContextStrokeEllipseInRect(context, circle)
                val d = 4.0
                CGContextSetLineWidth(context, 1.6)
                CGContextBeginPath(context)
                CGContextMoveToPoint(context, cx - d, cy - d); CGContextAddLineToPoint(context, cx + d, cy + d)
                CGContextMoveToPoint(context, cx + d, cy - d); CGContextAddLineToPoint(context, cx - d, cy + d)
                CGContextStrokePath(context)
            }
        }
    }
}

@Composable
internal fun PdfMarkupChrome(editor: InkEditor, palette: ToolbarPalette) {
    val pdf = editor.pdfInteraction ?: return
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)

    // Note edit modal dialog.
    pdf.editingNoteFor?.let { editing ->
        MarkupNoteDialog(
            initial = editing.markup.note.orEmpty(),
            palette = palette,
            style = style,
            onDismiss = { pdf.editingNoteFor = null },
            onSave = { updated ->
                pdf.saveNote(editing, updated)
                pdf.editingNoteFor = null
            },
        )
    }

    if (editor.active || pdf.tracking) return
    val anchor = pdf.anchor ?: return
    val peek = pdf.peekingNote
    val sel = pdf.settledSelection
    val mark = pdf.selectedMarkup
    if (peek == null && sel == null && mark == null) return

    val shape = RoundedCornerShape(MenuSize.corner)
    Layout({
        when {
            peek != null -> {
                Column(
                    Modifier.widthIn(min = 180.dp, max = 300.dp).clip(shape)
                        .background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                        .padding(Space.s12),
                ) {
                    BasicText(peek.markup.note.orEmpty(), style = style)
                    if (!editor.effectiveReadOnly) {
                        Row(Modifier.padding(top = Space.s8), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                            SmallTextAction(text("edit"), palette, style) {
                                val target = peek
                                pdf.peekingNote = null
                                pdf.editingNoteFor = target
                            }
                            SmallTextAction(text("close"), palette, style) { pdf.peekingNote = null }
                        }
                    }
                }
            }
            sel != null && !editor.effectiveReadOnly -> {
                val link = pdf.linkForSelection(sel)
                Row(
                    Modifier.clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChromeIconButton(text("markup_highlight"), XnotesIcons.highlight, false, palette) { pdf.applySelectionAs(MarkupType.HIGHLIGHT) }
                    ChromeIconButton(text("underline"), XnotesIcons.underline, false, palette) { pdf.applySelectionAs(MarkupType.UNDERLINE) }
                    ChromeIconButton(text("strikethrough"), XnotesIcons.strikethrough, false, palette) { pdf.applySelectionAs(MarkupType.STRIKEOUT) }
                    ChromeIconButton(text("markup_squiggly"), XnotesIcons.squiggly, false, palette) { pdf.applySelectionAs(MarkupType.SQUIGGLY) }
                    ChromeIconButton(text("copy"), XnotesIcons.copy, false, palette) { pdf.copySelection() }
                    if (link != null) {
                        ChromeIconButton(text("open_link"), XnotesIcons.link, false, palette) {
                            pdf.followLink(link)
                            pdf.clear()
                        }
                    }
                }
            }
            mark != null && !editor.effectiveReadOnly -> {
                val link = pdf.linkForMarkup(mark)
                Row(
                    Modifier.clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolSettings.swatches(editor.dark).forEachIndexed { idx, swatch ->
                        val c = Color(swatch.r, swatch.g, swatch.b)
                        val chosen = mark.markup.color.r == swatch.r && mark.markup.color.g == swatch.g && mark.markup.color.b == swatch.b
                        Box(
                            Modifier.size(MinTouchTarget)
                                .clickable(role = Role.Button) { pdf.recolorSelected(swatch) }
                                .semantics { contentDescription = text("markup_colour") + " ${idx + 1}"; selected = chosen },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.size(24.dp)
                                    .then(if (chosen) Modifier.border(ToolbarSize.swatchRing, c, CircleShape) else Modifier)
                                    .padding(Space.s4).clip(CircleShape).background(c),
                            )
                        }
                    }
                    Box(Modifier.width(MenuSize.hairline).height(24.dp).background(palette.border))
                    ChromeIconButton(text("markup_highlight"), XnotesIcons.highlight, mark.markup.type == MarkupType.HIGHLIGHT, palette) { pdf.restyleSelected(MarkupType.HIGHLIGHT) }
                    ChromeIconButton(text("underline"), XnotesIcons.underline, mark.markup.type == MarkupType.UNDERLINE, palette) { pdf.restyleSelected(MarkupType.UNDERLINE) }
                    ChromeIconButton(text("strikethrough"), XnotesIcons.strikethrough, mark.markup.type == MarkupType.STRIKEOUT, palette) { pdf.restyleSelected(MarkupType.STRIKEOUT) }
                    ChromeIconButton(text("markup_squiggly"), XnotesIcons.squiggly, mark.markup.type == MarkupType.SQUIGGLY, palette) { pdf.restyleSelected(MarkupType.SQUIGGLY) }
                    ChromeIconButton(text("markup_note"), XnotesIcons.note, !mark.markup.note.isNullOrBlank(), palette) { pdf.editingNoteFor = mark }
                    ChromeIconButton(text("copy"), XnotesIcons.copy, false, palette) {
                        if (mark.markup.text.isNotEmpty()) UIPasteboard.generalPasteboard.string = mark.markup.text
                    }
                    if (link != null) {
                        ChromeIconButton(text("open_link"), XnotesIcons.link, false, palette) { pdf.followLink(link) }
                    }
                    ChromeIconButton(text("delete"), XnotesIcons.trash, false, palette) { pdf.deleteSelected() }
                }
            }
            else -> Box(Modifier.size(0.dp))
        }
    }, Modifier.fillMaxSize()) { measurables, constraints ->
        val bar = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val gap = MenuSize.gap.roundToPx(); val edge = MenuSize.edge.roundToPx()
        fun px(points: Double) = points.toFloat().dp.toPx().roundToInt()
        val x = (px(anchor.x + anchor.w / 2) - bar.width / 2).coerceIn(edge, maxOf(edge, constraints.maxWidth - bar.width - edge))
        val above = px(anchor.y) - gap - bar.height
        val y = if (above >= edge) above else minOf(px(anchor.y + anchor.h) + gap, maxOf(edge, constraints.maxHeight - bar.height - edge))
        layout(constraints.maxWidth, constraints.maxHeight) { bar.place(x, y) }
    }
}

@Composable
private fun ChromeIconButton(
    label: String,
    icon: ImageVector,
    chosen: Boolean,
    palette: ToolbarPalette,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(MinTouchTarget)
            .background(if (chosen) palette.selectionBackground else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon, contentDescription = null,
            modifier = Modifier.size(ToolbarSize.icon),
            colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.text),
        )
    }
}

@Composable
private fun SmallTextAction(label: String, palette: ToolbarPalette, style: TextStyle, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Space.s6)
    Box(
        Modifier.heightIn(min = MinTouchTarget).clip(shape)
            .background(palette.fill).border(MenuSize.hairline, palette.border, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s12),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(label, style = style.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium))
    }
}

@Composable
private fun MarkupNoteDialog(
    initial: String,
    palette: ToolbarPalette,
    style: TextStyle,
    onDismiss: () -> Unit,
    onSave: (String?) -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    val shape = RoundedCornerShape(MenuSize.corner)
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.width(340.dp).clip(shape)
                .background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(text("markup_note"), style = style.copy(fontSize = TextSize.title, fontWeight = FontWeight.SemiBold))
            Box(
                Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 200.dp)
                    .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8))
                    .padding(Space.s12),
            ) {
                if (draft.isEmpty()) {
                    BasicText(text("markup_note_hint"), style = style.copy(color = palette.secondary))
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = style,
                    cursorBrush = SolidColor(palette.text),
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (initial.isNotBlank()) {
                    SmallTextAction(text("delete"), palette, style) { onSave(null) }
                } else {
                    Spacer(Modifier.width(Space.s4))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                    SmallTextAction(text("cancel"), palette, style, onClick = onDismiss)
                    val saveShape = RoundedCornerShape(Space.s6)
                    Box(
                        Modifier.heightIn(min = MinTouchTarget).clip(saveShape)
                            .background(palette.selectionBackground)
                            .clickable(role = Role.Button) { onSave(draft) }
                            .padding(horizontal = Space.s16),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(text("save"), style = style.copy(color = palette.selectionForeground, fontSize = TextSize.body, fontWeight = FontWeight.Medium))
                    }
                }
            }
        }
    }
}
