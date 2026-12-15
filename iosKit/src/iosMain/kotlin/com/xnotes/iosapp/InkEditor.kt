package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.*
import com.xnotes.core.infinite.AddCanvasItem
import com.xnotes.core.infinite.EraseCanvasItems
import com.xnotes.core.infinite.EraseSession
import com.xnotes.core.infinite.Waypoint
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.EraseRule
import com.xnotes.core.model.ImageItem
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.TextMarkup
import com.xnotes.core.model.sourcePoint
import com.xnotes.core.pdf.MarkupPainter
import com.xnotes.core.stroke.HighlighterShape
import com.xnotes.core.stroke.StrokeEngine
import com.xnotes.core.stroke.RecognizedShape
import com.xnotes.core.stroke.Scribble
import com.xnotes.core.stroke.ShapeRecognizer
import com.xnotes.core.tools.*
import com.xnotes.edit.PageSpace
import com.xnotes.edit.PagedStrokeCapture
import com.xnotes.map.NodeId
import com.xnotes.pen.pencil.*
import com.xnotes.platform.ios.MetalViewport
import com.xnotes.storage.lite.*
import platform.Foundation.NSHomeDirectory
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle

internal class InkEditor(
    val session: LiteSession,
    private val worker: SaveWorker = SaveWorker.Background,
    val readOnly: Boolean = false,
    private val prefs: IosPreferencesState = AppPreferences,
    private val leave: () -> Unit,
) {
    internal val history = History()
    var codeHighlights by mutableStateOf(CodeHighlights())
    var fileName by mutableStateOf(session.path.name)
        private set
    fun renamed() { fileName = session.path.name }
    private val gestures = PencilGestures(Tool.PEN.id)
    var tool by mutableStateOf(Tool.PEN); private set
    private var previousTool: Tool = Tool.PEN
    private var lastSelection: Tool = Tool.PEN
    var active by mutableStateOf(false); private set
    var revision by mutableIntStateOf(0); private set
    private var historyCanUndo by mutableStateOf(false)
    val canUndo get() = historyCanUndo || (shapeDraw?.corners ?: 0) >= 2
    var canRedo by mutableStateOf(false); private set

    init {
        history.onPush = { cmd ->
            if (cmd is com.xnotes.map.MapStateCommand && !readOnly) {
                session.markEdited()
                revision++
                historyCanUndo = true
                canRedo = false
                canLeaveProtected = false
                warning = null
                invalidate?.invoke()
            }
        }
    }
    var popup by mutableStateOf<ToolPopup?>(null)
    val tools = ToolSettings()
    val ruler = RulerGuide()
    var dark by mutableStateOf(false)
    var readingMode by mutableStateOf(false); private set
    var replacing by mutableStateOf(false)
    val effectiveReadOnly: Boolean get() = readOnly || readingMode || replacing || released
    var pencilFocused: (() -> Boolean)? = null
    var onFocus: (() -> Unit)? = null
    var onReopenTab: (() -> Unit)? = null
    var onToggleTabs: (() -> Unit)? = null
    var onPreferences: (() -> Unit)? = null
    val finger: Boolean get() = prefs.fingerDrawing
    val hasPdf: Boolean get() {
        revision
        return session.note?.let { doc -> doc.pdfFile != null && doc.pages.any { it.pdfPage != null } } == true
    }
    var warning by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null)
    var noticeAction by mutableStateOf<Pair<String, () -> Unit>?>(null)
    var noticeDurationMs by mutableStateOf(3500L)
    val audio = EditorAudio(this)

    fun showNotice(message: String, action: Pair<String, () -> Unit>? = null, durationMs: Long = 3500L) {
        notice = message
        noticeAction = action
        noticeDurationMs = durationMs
    }

    fun markAudioUpdated() {
        session.markEdited()
        revision++
    }
    var canLeaveProtected by mutableStateOf(false); private set
    var saving by mutableStateOf(false); private set
    private var writingRevision = 0
    var onSaved: (() -> Unit)? = null
    private var pendingBack = false
    private var pendingBackground = false
    private var pendingAfterSave: (() -> Unit)? = null
    var invalidate: (() -> Unit)? = null
    /** Optional targeted single-page invalidation so finishing ink only redraws the touched page. */
    var invalidatePage: ((Int) -> Unit)? = null
    var dropSpace: InkSpace? = null
    var dropBounds = androidx.compose.ui.geometry.Rect.Zero
    var visibleCanvas by mutableStateOf<com.xnotes.core.geometry.Rect?>(null)
    var centerCanvas: ((Pt) -> Unit)? = null
    var liveCanvasView: MetalViewport? = null
    var liveCanvasWaypoint: Waypoint? = null
    var selection by mutableStateOf<ItemSelection?>(null)
    var pdfInteraction by mutableStateOf<PdfPageController?>(null)
    var insertSpace by mutableStateOf<InsertSpaceController?>(null)
    var shapeDraw by mutableStateOf<ShapeDrawController?>(null)
    var tapeDraw by mutableStateOf<TapeDrawController?>(null)
    var screenshot by mutableStateOf<ScreenshotController?>(null)
    var croppingImage by mutableStateOf<ImageItem?>(null)
    val aiChat by lazy { sharedAiController.Chat(openLatest = false) { session.documentId to session.path.name.substringBeforeLast('.') } }
    var aiOpen by mutableStateOf(false); private set

    fun showAi(open: Boolean) {
        if (open != aiOpen) {
            aiOpen = open
            if (open) aiChat.offerDocument(this) else {
                aiChat.discardEmptyDraft()
                screenshotSession = null
            }
        }
        aiCollapsed = false
    }
    var aiCollapsed by mutableStateOf(false)
    var screenshotSession: String? = null
    var captureCurrentPageForAi: (() -> String?)? = null
    var mapSession by mutableStateOf<CanvasMapSession?>(null)
    var writingIntoMapNode by mutableStateOf(false)
    var onRequestEnablePageIds: ((Int) -> Unit)? = null
    val selectionClipboard = SelectionClipboard()
    var textSurface by mutableStateOf<TextSurface?>(null)
    val search = DocumentSearchController(this)

    fun toggleReadingMode() {
        if (readOnly || session.note == null) return
        if (!readingMode) {
            if (!preparePanelChange()) return
            popup = null
            readingMode = true
            if (panels.shown == Panel.LAYERS) panels.shown = null
        } else {
            readingMode = false
        }
        invalidate?.invoke()
    }

    fun revealAllTapes(peel: Boolean) {
        val note = session.note
        if (note != null) {
            val page = panels.page?.takeIf(note.pages::contains) ?: note.pages.firstOrNull() ?: return
            var changed = false
            for (item in page.items) {
                if (item is com.xnotes.core.model.TapeItem && item.peeled != peel) {
                    item.peeled = peel
                    changed = true
                }
            }
            if (changed) {
                val idx = note.pages.indexOf(page)
                if (idx >= 0 && invalidatePage != null) invalidatePage?.invoke(idx) else invalidate?.invoke()
            }
            return
        }
        val canvas = session.canvas ?: return
        var changed = false
        for (item in canvas.items) {
            if (item is com.xnotes.core.model.TapeItem && item.peeled != peel) {
                item.peeled = peel
                canvas.itemChanged(item)
                changed = true
            }
        }
        if (changed) invalidate?.invoke()
    }

    /** The magic wand: while on, pen strokes fade away instead of landing on the page. */
    var wand by mutableStateOf(false); private set
    var fading: FadingInk? = null

    fun toggleWand() {
        if (effectiveReadOnly || active) return
        wand = !wand
        if (!wand) fading?.clear()
        popup = null
        if (wand && !tool.isStroke) select(tools.penStyle)
    }

    fun selectAll() {
        val page = session.note?.pages?.indexOf(panels.page) ?: 0
        if (page < 0) return
        if (!tool.selectsItems) select(Tool.SELECT)
        selection?.selectAll(page)
        invalidate?.invoke()
    }

    /** What was copied here, else the picture on the system clipboard, in the middle of the view. */
    fun pasteAtCentre() {
        val middle = viewport?.middle ?: return
        if (selectionClipboard.items.isNotEmpty() || session.canvas != null && com.xnotes.map.ui.MapPasteboard.fragment != null) {
            if (!tool.selectsItems) select(Tool.SELECT)
            selection?.pasteAt(middle)
            return
        }
        val image = IosImageInserter.clipboardImagePng() ?: return
        if (!IosImageInserter.insert(this, image)) showNotice(text("insert_image_failed"))
    }

    fun returnToPreviousTool() {
        if (!active && previousTool != tool) select(previousTool)
    }

    internal fun recordPolygon(command: Command) {
        history.push(command)
        edited()
        invalidate?.invoke()
    }

    fun recordText(command: Command) { if (effectiveReadOnly) return; history.push(command); edited() }
    internal fun syncHistoryFromMap() { if (effectiveReadOnly) return; edited(); invalidate?.invoke() }

    var zoomLocked by mutableStateOf(false)
    var zoomPercent by mutableIntStateOf(100); private set
    /** The open surface's own zooming, scrolling and fitting; null until one is on screen. */
    var viewport by mutableStateOf<EditorViewport?>(null)
    var autoScroll by mutableStateOf(false)

    var view by mutableStateOf(noteViews.load(session.documentId)); private set
    fun changeView(next: NoteView) {
        if (next == view) return
        noteViews.save(session.documentId, view, next)
        showView(next)
    }
    fun resetView() {
        noteViews.reset(session.documentId)
        showView(noteViews.defaults)
    }
    /** The shown view just became the default, so this note goes back to following it. */
    fun defaultsChanged() = resetView()
    private fun showView(next: NoteView) {
        if (next.pdfFilter != view.pdfFilter) com.xnotes.iosapp.home.HomeThumbs.refilter()
        // The ruler lies along the screen, so it is put away while the pages are turned.
        if (next.rotation != 0 && ruler.visible) ruler.toggle()
        view = next
        invalidate?.invoke()
    }
    var zoomTick by mutableIntStateOf(0); private set

    fun showZoom(ratio: Double) {
        noteZoom(ratio)
        zoomTick++
    }

    /** Takes the percentage without bringing up the pill over the page. */
    fun noteZoom(ratio: Double) {
        val percent = kotlin.math.round(ratio * 100).toInt().coerceAtLeast(1)
        if (percent != zoomPercent) zoomPercent = percent
    }

    val panels = DocumentPanels(this)
    val canChangePanel get() = !active || selection?.tracking == true || pdfInteraction?.tracking == true ||
        insertSpace?.tracking == true || shapeDraw?.tracking == true || tapeDraw?.tracking == true ||
        screenshot?.tracking == true || mapSession?.controller?.gestureActive == true
    private var cancelPointer: (() -> Unit)? = null
    private class PanelCommand(command: Command) : Command by command

    fun preparePanelChange(): Boolean {
        if (!canChangePanel) return false
        textSurface?.finishEditing()
        mapSession?.controller?.commitTitle()
        if (selection?.tracking == true || pdfInteraction?.tracking == true || insertSpace?.tracking == true ||
            shapeDraw?.tracking == true || tapeDraw?.tracking == true || screenshot?.tracking == true ||
            mapSession?.controller?.gestureActive == true) cancelPointer?.invoke()
        selection?.clear()
        pdfInteraction?.clear()
        insertSpace?.cancel()
        shapeDraw?.cancel()
        shapeDraw?.finishPolygonDraft()
        tapeDraw?.cancel()
        screenshot?.cancel()
        return !active
    }

    inline fun editPanel(edit: () -> Command?): Boolean {
        if (effectiveReadOnly || !preparePanelChange()) return false
        finishPanelEdit(edit())
        return true
    }

    private fun finishPanelEdit(command: Command?) {
        command?.let { history.push(PanelCommand(it)) }
        edited()
        mapSession?.refresh()
        invalidate?.invoke()
    }
    private var surfaces = 0
    private var released = false
    fun tryAttachSurface(): Boolean {
        if (released) return false
        surfaces++
        return true
    }
    fun releaseSurface() { surfaces--; closeIfDone() }

    enum class Replacement { WAIT, READY, FAILED }

    val replacementIdle: Boolean
        get() {
            val map = mapSession
            map?.mapVersion // Observe changes to the non-Compose map controller.
            return !active && !saving && textSurface?.composing != true &&
                map?.controller?.gestureActive != true && map?.controller?.titleField == null
        }

    // A Files request must not settle or cancel an in-flight gesture on the user's behalf.
    fun prepareReplacement(): Replacement {
        if (released || pendingBack) return Replacement.FAILED
        if (readOnly) return Replacement.READY
        if (!replacementIdle) return Replacement.WAIT
        if (warning != null || pendingAfterSave != null) return Replacement.FAILED
        shapeDraw?.finishPolygonDraft()
        com.xnotes.iosapp.audio.Recording.stopFor(audio)
        if (session.dirty) save()
        return when {
            saving -> Replacement.WAIT
            warning != null || session.dirty -> Replacement.FAILED
            else -> Replacement.READY
        }
    }

    var onClosed: (() -> Unit)? = null

    fun releaseOwner() {
        if (released) return
        com.xnotes.iosapp.audio.Recording.stopFor(audio)
        com.xnotes.iosapp.audio.Playback.closeFor(audio)
        showAi(false)
        pencilFocused = null
        onFocus = null
        onReopenTab = null
        onToggleTabs = null
        onPreferences = null
        onRequestEnablePageIds = null
        onSaved = null
        cancelPointer?.invoke()
        selection?.clear()
        pdfInteraction?.clear()
        insertSpace?.cancel()
        shapeDraw?.cancel()
        shapeDraw?.finishPolygonDraft()
        tapeDraw?.cancel()
        screenshot?.cancel()
        search.close()
        croppingImage = null
        mapSession?.controller?.commitTitle()
        textSurface?.close()
        released = true
        // A scene can be torn down independently of the normal save-before-replacement path.
        if (!saving) finishRelease()
    }

    private fun finishRelease() {
        if (!readOnly && !canLeaveProtected && session.dirty) {
            val recovery = session.beginRecovery()
            if (recovery != null) {
                saving = true
                worker.launch({ recovery.run() }) { saving = false; closeIfDone() }
                return
            }
        }
        closeIfDone()
    }
    private fun closeIfDone() {
        if (surfaces != 0 || !released || saving) return
        try { session.close() } finally {
            onClosed?.invoke()
            onClosed = null
        }
    }

    fun select(next: Tool) {
        if (effectiveReadOnly) return
        val resolved = if (next == Tool.PEN) tools.penStyle else next
        if (resolved in PEN_STYLES && resolved != tools.penStyle) tools.setPenStyle(resolved)
        if (resolved != tool) {
            lastSelection = tool
            if (tool != Tool.SCREENSHOT && tool != Tool.ERASER) previousTool = tool
            cancelPointer?.invoke()
            if (!active) leaveTool()
        }
        if (!active) { gestures.manualSelect(resolved.id); tool = resolved; popup = null }
    }
    private fun leaveTool() {
        screenshotSession = null
        selection?.clear()
        pdfInteraction?.clear()
        insertSpace?.cancel()
        shapeDraw?.cancel()
        shapeDraw?.finishPolygonDraft()
        tapeDraw?.cancel()
        screenshot?.cancel()
        mapSession?.relatingMode = false
        mapSession?.controller?.commitTitle()
        textSurface?.close()
    }
    fun fingerTap(count: Int) {
        val action = prefs.tap(count)
        if (active || replacing || released) return
        if (action == FingerAction.TABS && prefs.tabsEnabled) { onToggleTabs?.invoke(); return }
        if (effectiveReadOnly) return
        fun toggle(target: Tool) = select(if (tool == target) lastSelection else target)
        when (action) {
            FingerAction.NONE, FingerAction.TABS -> Unit
            FingerAction.UNDO -> replay(true)
            FingerAction.REDO -> replay(false)
            FingerAction.PAN -> toggle(Tool.PAN)
            FingerAction.ERASER -> toggle(Tool.ERASER)
            FingerAction.LASSO -> toggle(Tool.LASSO)
            FingerAction.PREVIOUS -> select(lastSelection)
        }
    }

    fun toggleFinger() { if (!active) prefs.updateFingerDrawing(!prefs.fingerDrawing) }
    fun gesture(event: PencilGesture, action: PencilPreferredAction) {
        if (effectiveReadOnly || pencilFocused?.invoke() == false) return
        if (selection?.tracking == true || pdfInteraction?.tracking == true || insertSpace?.tracking == true ||
            mapSession?.controller?.gestureActive == true) cancelPointer?.invoke()
        val binding = if (event == PencilGesture.DOUBLE_TAP) prefs.doubleTapBinding else prefs.squeezeBinding
        apply(gestures.onGesture(event, action, binding, strokeActive = active))
    }
    private fun apply(outcome: PencilOutcome) {
        val next = Tool.fromId(outcome.tool) ?: tool
        if (tool != next) {
            lastSelection = tool
            if (tool != Tool.SCREENSHOT && tool != Tool.ERASER) previousTool = tool
            leaveTool()
            popup = null
        }
        tool = next
        for (cmd in outcome.commands) {
            when (cmd) {
                PencilGestures.SHOW_TOOL_PALETTE -> popup = if (popup != null) null else ToolPopup.of(tool) ?: ToolPopup.SETTINGS
                "undo" -> replay(true)
                "redo" -> replay(false)
            }
        }
    }

    fun begin(cancel: (() -> Unit)? = null) { check(!active && !effectiveReadOnly); cancelPointer = cancel; active = true; revision++ }
    fun end(command: Command?, cancelled: Boolean, touchedPages: Set<Int>? = null) {
        writingIntoMapNode = false
        if (command != null) {
            if (cancelled || effectiveReadOnly) command.undo() else { history.push(command); edited() }
            if (touchedPages != null && touchedPages.isNotEmpty() && invalidatePage != null) {
                touchedPages.forEach { invalidatePage?.invoke(it) }
            } else {
                invalidate?.invoke()
            }
        }
        cancelPointer = null; active = false
        if (cancelled) revision++
        apply(gestures.onStrokeEnd(cancelled))
        if (pendingBack || pendingBackground || pendingAfterSave != null) save(pendingBack, pendingBackground)
    }

    fun replay(undo: Boolean) {
        if (effectiveReadOnly) return
        if (selection?.tracking == true || pdfInteraction?.tracking == true || insertSpace?.tracking == true ||
            shapeDraw?.tracking == true || mapSession?.controller?.gestureActive == true) cancelPointer?.invoke()
        shapeDraw?.finishPolygonDraft()
        textSurface?.settle()
        mapSession?.controller?.settleForHistory()
        if (active || !(if (undo) canUndo else canRedo)) return
        val panelEdit = (if (undo) history.nextUndo else history.nextRedo) is PanelCommand
        if (panelEdit) {
            textSurface?.finishEditing()
            pdfInteraction?.clear()
        }
        selection?.clear()
        if (undo) history.undo() else history.redo()
        pdfInteraction?.refreshModels()
        mapSession?.refresh()
        com.xnotes.iosapp.audio.Playback.closeIfGone(audio)
        edited(); invalidate?.invoke(); textSurface?.replayed()
        if (panelEdit) search.pagesChanged()
    }

    private fun edited() {
        session.markEdited(); revision++
        panels.pages.prune()
        historyCanUndo = history.canUndo; canRedo = history.canRedo
        canLeaveProtected = false; warning = null
    }

    fun saveAndThen(after: () -> Unit) {
        if (readOnly) {
            after()
            return
        }
        mapSession?.controller?.commitTitle()
        pendingAfterSave = after
        save()
    }

    fun save(back: Boolean = false, background: Boolean = false) {
        if (back) com.xnotes.iosapp.audio.Recording.stopFor(audio)
        if (readOnly) {
            if (back) leave()
            return
        }
        if ((back || background || pendingAfterSave != null) &&
            (selection?.tracking == true || pdfInteraction?.tracking == true || insertSpace?.tracking == true ||
                shapeDraw?.tracking == true || mapSession?.controller?.gestureActive == true)) {
            cancelPointer?.invoke()
        }
        if (back || background || pendingAfterSave != null) {
            shapeDraw?.finishPolygonDraft()
            mapSession?.controller?.commitTitle()
        }
        if (active) { pendingBack = pendingBack || back; pendingBackground = pendingBackground || background; return }
        val text = textSurface
        if (text?.target?.input?.marked != null) {
            if (!back) { text.withCommittedText { saveStable(false, background) }; return }
            text.settle()
        }
        saveStable(back, background)
    }

    private fun saveStable(back: Boolean, background: Boolean) {
        if (saving) { pendingBack = pendingBack || back; pendingBackground = pendingBackground || background; return }
        pendingBack = false; pendingBackground = false
        liveCanvasWaypoint?.let { wp -> session.canvas?.lastView = wp }
        val job = session.beginSave() ?: return finishSave(LiteSave.Saved, back, background)
        writingRevision = revision
        saving = true
        worker.launch({ try { job.run() } catch (_: Exception) { null } }) { result ->
            saving = false
            if (result == LiteSave.Saved) {
                com.xnotes.iosapp.audio.Recording.saved(audio.documentId, audio.currentRids())
                ActiveDocuments.notifyChange()
                onSaved?.invoke()
            }
            finishSave(result, back, background)
        }
    }

    private fun finishSave(result: LiteSave?, back: Boolean, background: Boolean) {
        val recovery = if (background && !released && session.dirty) session.beginRecovery() else null
        if (recovery == null) return report(result, back, recovered = false)
        writingRevision = revision
        saving = true
        worker.launch({ recovery.run() }) { recovered ->
            saving = false
            report(result, back, recovered)
        }
    }

    private fun report(result: LiteSave?, back: Boolean, recovered: Boolean) {
        val backgroundCopy = if (recovered) session.registeredRecoveryCopy else null
        val location = backgroundCopy ?: when (result) {
            is LiteSave.Failed -> result.protectedCopy
            is LiteSave.Conflict -> result.protectedCopy
            else -> null
        }
        canLeaveProtected = location != null && location == session.registeredRecoveryCopy && writingRevision == revision
        val displayPath = location?.toString()?.removePrefix(NSHomeDirectory().trimEnd('/') + "/")
        warning = when {
            result == LiteSave.Saved -> null
            location == null -> text("save_unprotected")
            !canLeaveProtected -> text("save_unverified") + " " + displayPath
            else -> text(if (result is LiteSave.Conflict) "save_conflict" else "save_failed") + " " + displayPath
        }
        if (result != LiteSave.Saved) pendingAfterSave = null
        if (released) {
            if (result == LiteSave.Saved && writingRevision == revision) return closeIfDone()
            return finishRelease()
        }
        if (result == LiteSave.Saved && !session.dirty) {
            val after = pendingAfterSave
            if (after != null) {
                pendingAfterSave = null
                after()
                return
            }
            if (back) return leave()
        }
        if (pendingBack || pendingBackground || ((back || pendingAfterSave != null) && result == LiteSave.Saved)) save(pendingBack || back, pendingBackground)
    }

    fun leaveProtected() { if (!active && canLeaveProtected) leave() }
}

internal fun ToolConfig.eraserRadius(zoom: Double) = if (scale) baseWidth else baseWidth / zoom

internal class InkGesture(private val editor: InkEditor, private val space: PageSpace, pressure: Boolean) {
    private val session = editor.session
    private val tool = editor.tool
    private val config = editor.tools.config(tool, editor.dark)
    // Erasing never uses pressure. Waiting for force estimates would lag behind the tip.
    private val feed = PencilFeed(pressure && tool != Tool.ERASER)
    var eraserPoint: Pt? = null
        private set
    val eraserRadius get() = config.eraserRadius(space.zoom)
    private val guide = if (tool.isStroke && editor.ruler.visible) RulerStroke(editor.ruler, space) else null
    /** The wand's ink never becomes an item, so nothing snaps it, files it or scribbles with it. */
    private val ephemeral = editor.wand && tool.isStroke
    private var finished = false
    private val capture = PagedStrokeCapture(space)
    private val retired = mutableListOf<PagedStrokeCapture.Segment>()
    private val canvasEraser = if (tool == Tool.ERASER) session.canvas?.let { EraseSession(it, editor.mapSession?.newInkEraser()) } else null
    private val pagedEraser = if (tool == Tool.ERASER) session.note?.let(::PageEraser) else null
    private var mapNodeTarget: NodeId? = null
    private var mapNodeStart: Pt? = null
    var snappedPage: Int? = null; private set
    var snappedShape: RecognizedShape? = null; private set
    private var snappedConfig: ToolConfig? = null

    private fun snappedHighlighter(): Stroke? {
        if (tool != Tool.HIGHLIGHTER) return null
        return HighlighterShape.trace(capture.live ?: return null, snappedShape ?: return null)
    }

    fun snappedShapeItem(): com.xnotes.core.model.ShapeItem? {
        val snap = snappedShape ?: return null
        if (tool == Tool.HIGHLIGHTER) return null
        val cfg = snappedConfig ?: capture.live?.config ?: config
        return snap.toShape(
            color = cfg.rgba,
            width = StrokeEngine.meanWidth(capture.live?.samples.orEmpty(), cfg.baseWidth, cfg.pressureEnabled, cfg.pressureMinFactor),
            fill = null,
            neon = cfg.neon,
            neonStrength = cfg.neonStrength,
            dashed = tool == Tool.DASHED,
            dashLength = cfg.dashLength,
            dashGap = cfg.dashGap,
        )
    }

    fun trySnapShape(): Boolean {
        if (guide?.followed == true) return false
        if (finished || ephemeral || !editor.tools.canSnap(tool) || mapNodeTarget != null || retired.isNotEmpty()) return false
        val live = capture.live ?: return false
        val page = capture.page ?: return false
        // Combine committed samples, stabilizer nib tip, and queued actual PencilFeed samples
        // (excluding speculative predicted touches), then trim stationary dwell-jitter points.
        val rawPts = ArrayList<Pt>(live.samples.size + 16)
        for (s in live.samples) rawPts.add(s.pos)
        live.tip?.pos?.let { tip ->
            if (rawPts.isEmpty() || rawPts.last().distanceTo(tip) > 0.25) rawPts.add(tip)
        }
        for (tail in feed.pendingActual()) {
            val pt = space.toPage(page, Pt(tail.x, tail.y))
            if (rawPts.isEmpty() || rawPts.last().distanceTo(pt) > 0.25) rawPts.add(pt)
        }
        val dwellTrimTol = (4.5 / space.zoom).coerceAtLeast(1.5)
        if (rawPts.size > 8) {
            val tip = rawPts.last()
            var end = rawPts.lastIndex
            while (end > 7 && rawPts[end - 1].distanceTo(tip) <= dwellTrimTol) end--
            if (end < rawPts.lastIndex) rawPts.subList(end + 1, rawPts.size).clear()
        }
        if (rawPts.size < 8) return false
        val recognized = ShapeRecognizer.recognizePoints(rawPts) ?: return false
        snappedPage = page
        snappedShape = recognized
        snappedConfig = live.config
        return true
    }

    /** After snapping to a line/arrow, dragging before lifting lets the user steer the endpoint cleanly. */
    fun adjustSnappedEnd(contentPt: Pt): Boolean {
        val current = snappedShape ?: return false
        val page = snappedPage ?: return false
        if (current.kind != com.xnotes.core.shapes.ShapeKind.LINE && current.kind != com.xnotes.core.shapes.ShapeKind.ARROW) return false
        val local = space.toPage(page, contentPt)
        val dx = local.x - current.start.x
        val dy = local.y - current.start.y
        val len = kotlin.math.hypot(dx, dy)
        val steered = if (len > 12.0) {
            val angle = kotlin.math.atan2(dy, dx)
            val snapRad = kotlin.math.PI / 45.0 // 4 degrees horizontal/vertical assist
            val nearestRight = kotlin.math.round(angle / (kotlin.math.PI / 2.0)) * (kotlin.math.PI / 2.0)
            if (kotlin.math.abs(angle - nearestRight) <= snapRad) {
                Pt(current.start.x + kotlin.math.cos(nearestRight) * len, current.start.y + kotlin.math.sin(nearestRight) * len)
            } else local
        } else local
        snappedShape = current.copy(end = steered)
        return true
    }

    fun begin(sample: PencilSample, cancel: () -> Unit = { finish(emptyList(), true) }) {
        editor.begin(cancel)
        val page = if (tool == Tool.ERASER) null else capture.writablePageAt(Pt(sample.x, sample.y))
        val first = feed.begin(if (page == null) sample else guide?.apply(sample) ?: sample)
        val point = Pt(first.x, first.y)
        if (tool == Tool.ERASER) {
            val hit = erase(point)
            notifyErased(hit)
        } else {
            if (page == null) return
            if (ephemeral) editor.fading?.rest()
            if (session.canvas != null && tool.isStroke && !ephemeral) {
                val target = editor.mapSession?.controller?.inkTarget(point)
                mapNodeTarget = target
                mapNodeStart = if (target != null) point else null
                editor.writingIntoMapNode = target != null
            }
            capture.beginOnPage(page, point, first.pressure, tool, config, first.timeMs, space.zoom)
        }
    }

    fun move(actual: List<PencilSample>, predicted: List<PencilSample>) {
        if (finished) return
        if (guide == null || !capture.active) accept(feed.move(actual, predicted))
        else accept(feed.move(actual.map(guide::apply), guide.predict(predicted)))
    }
    fun update(index: Long, force: Double, maxForce: Double) { if (!finished) accept(feed.update(index, force, maxForce)) }

    fun needsLayerComposition(handles: (Int) -> Boolean) = !ephemeral && capture.active && (capture.page?.let(handles) == true ||
        retired.any { handles(it.page) } || feed.wetTail().any { space.pageAt(Pt(it.x, it.y))?.let(handles) == true })

    fun preview(draw: (Int, Stroke) -> Unit) {
        if (finished) return
        fun emit(page: Int, stroke: Stroke) {
            val start = mapNodeStart
            val shown = if (start != null) editor.mapSession?.clippedWetStroke(start, stroke) ?: stroke else stroke
            draw(page, shown)
        }
        retired.forEach { emit(it.page, it.stroke) }
        val live = capture.live ?: return
        val page = checkNotNull(capture.page)
        snappedHighlighter()?.let { emit(page, it); return }
        emit(page, live)
        val tail = feed.wetTail()
        if (tail.isEmpty()) return
        val last = live.samples.last()
        val preview = PagedStrokeCapture(space)
        preview.beginOnPage(page, space.fromPage(page, last.pos), last.pressure, tool, live.config, tail.first().timeMs, live.speedScale)
        tail.forEach { sample -> preview.move(Pt(sample.x, sample.y), sample.pressure, sample.timeMs, force = true, rulerVisible = guide != null)?.let { emit(it.fromPage, it.retired) } }
        emit(checkNotNull(preview.page), checkNotNull(preview.live))
    }

    private fun accept(points: List<PencilFeed.Released>, up: Boolean = false) {
        var canvasErased = false
        val pagedHit = mutableSetOf<Int>()
        points.forEachIndexed { index, sample ->
            val point = Pt(sample.x, sample.y)
            if (tool == Tool.ERASER) {
                val hit = erase(point)
                if (canvasEraser != null && hit.isNotEmpty()) canvasErased = true
                else pagedHit.addAll(hit)
            } else capture.move(point, sample.pressure, sample.timeMs, force = up && index == points.lastIndex, rulerVisible = guide != null)?.let {
                retired += PagedStrokeCapture.Segment(it.retired, it.fromPage)
            }
        }
        if (canvasErased) editor.invalidate?.invoke()
        else if (pagedHit.isNotEmpty()) notifyErased(pagedHit)
    }

    private fun notifyErased(pages: Set<Int>) {
        if (pages.isEmpty()) return
        val perPage = editor.invalidatePage
        if (session.note != null && perPage != null) pages.forEach(perPage)
        else editor.invalidate?.invoke()
    }

    private fun erase(point: Pt): Set<Int> {
        eraserPoint = point
        val radius = eraserRadius
        if (canvasEraser != null) return if (canvasEraser.erase(point.x, point.y, radius, config.eraseMode == EraseMode.AREA) != null) setOf(0) else emptySet()
        return pagedEraser?.erase(point, space, radius, config) ?: emptySet()
    }

    fun finish(last: List<PencilSample>, cancelled: Boolean) {
        if (finished) return
        finished = true
        val targetNode = mapNodeTarget
        mapNodeTarget = null; mapNodeStart = null
        val snapItem: CanvasItem? = snappedHighlighter() ?: snappedShapeItem()
        val snapPage = snappedPage
        snappedShape = null; snappedPage = null; snappedConfig = null
        var touchedPages: Set<Int>? = null
        val command = if (cancelled) {
            feed.cancel(); capture.cancel(); null
        } else if (snapItem != null && snapPage != null && space.writable(snapPage)) {
            feed.cancel(); capture.cancel()
            val item = snapItem
            editor.audio.stamp(item)
            touchedPages = setOf(snapPage)
            (session.note?.let { doc ->
                val page = doc.pages[snapPage]
                page.layers.adopt(item)
                AddItem(page, item)
            } ?: session.canvas?.let { c ->
                c.layers.adopt(item)
                AddCanvasItem(c, item)
            })?.also { it.redo() }
        } else {
            accept(feed.end(if (guide == null || !capture.active) last else last.map(guide::apply)), up = true)
            val segments = capture.finish().filter { space.writable(it.page) }
            if (ephemeral) {
                editor.fading?.hold(segments)
                null
            } else if (targetNode != null && editor.mapSession != null) {
                val mapCtrl = editor.mapSession!!.controller
                segments.forEach { (stroke, _) ->
                    stroke.trimToSize()
                    mapCtrl.writeInk(targetNode, stroke)
                }
                null
            } else {
                val scribbleCmd = if (tool.isStroke && tool != Tool.HIGHLIGHTER && editor.tools.scribbleErase && segments.size == 1) {
                    val (stroke, segPage) = segments.single()
                    tryScribbleErase(stroke, segPage)?.also {
                        touchedPages = setOf(segPage)
                        UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight).impactOccurred()
                    }
                } else null
                if (scribbleCmd != null) {
                    scribbleCmd
                } else {
                    if (session.note != null && segments.isNotEmpty()) touchedPages = segments.map { it.page }.toSet()
                    val additions = segments.map { (stroke, index) ->
                        stroke.trimToSize()
                        editor.audio.stamp(stroke)
                        (session.note?.let { AddItem(it.pages[index], stroke) } ?: AddCanvasItem(checkNotNull(session.canvas), stroke)).also { it.redo() }
                    }
                    additions.takeIf { it.isNotEmpty() }?.let(::CompositeCommand)
                }
            }
        }
        val eraserPages = pagedEraser?.touchedPages()?.takeIf { it.isNotEmpty() }
        val finalCmd = command ?: canvasEraser?.buildCommand() ?: pagedEraser?.command()
        eraserPoint = null
        guide?.finish()
        editor.end(finalCmd, cancelled, touchedPages ?: eraserPages)
        if (!cancelled && tool == Tool.ERASER && editor.tool == Tool.ERASER && finalCmd != null && editor.tools.eraserAutoReturn) {
            editor.returnToPreviousTool()
        }
    }

    private fun tryScribbleErase(stroke: Stroke, pageIndex: Int): Command? {
        val dpPerUnit = space.zoom
        if (dpPerUnit <= 0.0 || stroke.sampleCount < 6) return null
        val path = List(stroke.sampleCount) { Pt(stroke.xAt(it), stroke.yAt(it)) }
        val passes = Scribble.passes(path, dpPerUnit) ?: return null
        val radius = stroke.config.baseWidth / 2.0 + Scribble.TOUCH_DP / dpPerUnit
        val reach = Rect.bounding(path).outset(radius)
        val note = session.note
        if (note != null) {
            val page = note.pages.getOrNull(pageIndex) ?: return null
            val candidates = ArrayList<Any>()
            page.items.filterTo(candidates) { page.layers.editable(it) && EraseRule.erasable(it) && it.paintBounds().intersects(reach) }
            if (editor.tools.eraseMarkups) candidates.addAll(page.markups)
            val ptPerPx = 72.0 / note.dpi
            val taken = Scribble.taken(passes, radius, candidates) { c, x, y, r ->
                when (c) {
                    is CanvasItem -> EraseRule.touchesLine(c, x, y, r)
                    is TextMarkup -> page.sourcePoint(Pt(x, y))?.let { at -> MarkupPainter.touches(c, at.x * ptPerPx, at.y * ptPerPx, r * ptPerPx) } == true
                    else -> false
                }
            }
            if (taken.isEmpty()) return null
            val items = taken.filterIsInstance<CanvasItem>().sortedBy { item -> page.items.indexOfFirst { it === item } }
            val marks = taken.filterIsInstance<TextMarkup>()
            val cmds = ArrayList<Command>()
            if (items.isNotEmpty()) {
                cmds += EraseItems(items.map { page to it }).also { it.redo() }
            }
            for (m in marks) cmds += RemoveMarkup(page, m).also { it.redo() }
            return cmds.singleOrNull() ?: cmds.takeIf { it.isNotEmpty() }?.let(::CompositeCommand)
        }
        val canvas = session.canvas ?: return null
        val candidates = canvas.items.filter { canvas.layers.editable(it) && EraseRule.erasable(it) && it.paintBounds().intersects(reach) }
        val taken = Scribble.taken(passes, radius, candidates) { c, x, y, r -> EraseRule.touchesLine(c, x, y, r) }
        if (taken.isEmpty()) return null
        return EraseCanvasItems.capture(canvas, taken).also { it.redo() }
    }
}
