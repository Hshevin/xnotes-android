package com.xnotes.iosapp

import com.xnotes.edit.PageSpace
import platform.UIKit.interactions
import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.Document
import com.xnotes.core.model.Page
import com.xnotes.core.tools.Tool
import com.xnotes.format.DocumentCodec
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.pen.pencil.PencilGesture
import com.xnotes.pen.pencil.PencilPreferredAction
import com.xnotes.pen.pencil.PencilSample
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import kotlin.test.*

class InkEditorTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "ink-editor-${Uuids.random()}"
    private val documents = root / "Documents"
    private val path = documents / "pages.xnote"
    private lateinit var store: LiteStore
    private lateinit var editor: InkEditor
    private var left = false
    private val space = object : InkSpace {
        override val origin = Pt(0.0, 0.0)
        override fun paper(page: Int) = com.xnotes.core.geometry.Rect(0.0, page * 100.0, 100.0, 100.0)
        override fun night(page: Int) = false
        override val zoom = 1.0
        override fun pageAt(content: Pt) = if (content.y < 100) 0 else 1
        override fun toPage(page: Int, content: Pt) = content - Pt(0.0, page * 100.0)
        override fun fromPage(page: Int, local: Pt) = local + Pt(0.0, page * 100.0)
        override fun hasPage(page: Int) = page in 0..1
        override fun writable(page: Int) = hasPage(page)
    }
    private fun opened() = assertIs<LiteOpen.Opened>(store.open(path)).session
    private fun sample(y: Double) = PencilSample(22.0, y, y / 1000, 1.0, 1.0, null, false)
    private fun begin(y: Double) = InkGesture(editor, space, pressure = false).also { it.begin(sample(y)) }
    private fun counts() = editor.session.note!!.pages.map { it.items.size }

    @BeforeTest fun prepare() {
        fs.createDirectories(documents)
        store = LiteStore(fs, documents, root / "Private", CgImageCodec, CgTextMeasurer)
        fs.write(path) { DocumentCodec(CgImageCodec, CgTextMeasurer).write(Document(mutableListOf(Page(100.0, 100.0), Page(100.0, 100.0))), this) }
        editor = InkEditor(opened(), SaveWorker.Inline) { left = true }
    }

    @AfterTest fun cleanup() { if (::editor.isInitialized) editor.releaseOwner(); fs.deleteRecursively(root) }

    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    @Test fun pencilInteractionExposesBothUIKitCallbacksAndDetaches() {
        val input = InkInput(editor, space, PaneTouches(editor)) {}
        val interaction = input.interactions.filterIsInstance<platform.UIKit.UIPencilInteraction>().single()
        assertSame(input, interaction.delegate)
        assertTrue(interaction.enabled)
        for (selector in listOf("pencilInteraction:didReceiveTap:", "pencilInteraction:didReceiveSqueeze:")) {
            assertTrue(input.respondsToSelector(platform.Foundation.NSSelectorFromString(selector)), selector)
        }
        input.close()
        assertNull(interaction.view)
    }

    @Test fun eraserTracksActualSamplesWithoutWaitingForPressure() {
        editor.select(Tool.ERASER)
        val action = InkGesture(editor, space, pressure = true)
        action.begin(sample(10.0))
        assertEquals(Pt(22.0, 10.0), action.eraserPoint)
        val actual = sample(20.0).copy(forcePending = true, estimationIndex = 1)
        action.move(listOf(actual), listOf(sample(35.0)))
        assertEquals(Pt(22.0, 20.0), action.eraserPoint)
        action.finish(emptyList(), true)
        assertNull(action.eraserPoint)
        val config = editor.tools.config(Tool.ERASER, editor.dark)
        assertEquals(config.baseWidth * 3, config.copy(scale = true).eraserRadius(3.0) * 3)
        assertEquals(config.baseWidth, config.copy(scale = false).eraserRadius(3.0) * 3, 1e-8)
    }

    @Test fun shortcutEraserReturnsToTheActualPreviousTool() {
        editor.select(Tool.HIGHLIGHTER)
        editor.gesture(PencilGesture.DOUBLE_TAP, PencilPreferredAction.SWITCH_ERASER)
        assertEquals(Tool.ERASER, editor.tool)
        editor.returnToPreviousTool()
        assertEquals(Tool.HIGHLIGHTER, editor.tool)
    }

    @Test fun predictedPageAndQueuedToolDisappearOnCancel() {
        val action = begin(90.0)
        action.move(emptyList(), listOf(sample(115.0)))
        val wetPages = mutableSetOf<Int>()
        action.preview { page, _ -> wetPages += page }
        assertEquals(setOf(0, 1), wetPages)
        editor.gesture(PencilGesture.SQUEEZE, PencilPreferredAction.SWITCH_ERASER)
        assertEquals(Tool.PEN, editor.tool)
        action.finish(emptyList(), true)
        assertEquals(Tool.PEN, editor.tool)
        assertEquals(listOf(0, 0), counts())
        assertFalse(editor.session.dirty); assertFalse(editor.canUndo)
    }

    @Test fun backAndBackgroundWaitForPenUpAndSaveAllPagesTogether() {
        begin(10.0).finish(listOf(sample(20.0)), false)
        val action = begin(90.0)
        editor.gesture(PencilGesture.DOUBLE_TAP, PencilPreferredAction.SWITCH_ERASER)
        editor.save(background = true); editor.save(back = true)
        assertFalse(left); assertTrue(editor.session.dirty)
        opened().use { assertEquals(listOf(0, 0), it.note!!.pages.map { page -> page.items.size }) }
        action.finish(listOf(sample(118.0)), false)
        assertTrue(left, editor.warning); assertFalse(editor.session.dirty); assertEquals(Tool.ERASER, editor.tool)
        opened().use { assertEquals(listOf(2, 1), it.note!!.pages.map { page -> page.items.size }) }
        editor.replay(true); assertEquals(listOf(1, 0), counts())
        editor.replay(false); assertEquals(listOf(2, 1), counts())
    }

    @Test fun cancellingEraserBeforeBackgroundSavePreservesOriginalStroke() {
        begin(20.0).finish(listOf(sample(30.0)), false)
        editor.save()
        assertNull(editor.warning)
        val bytes = fs.read(path) { readByteArray() }
        editor.select(Tool.ERASER)
        val action = begin(25.0)
        assertEquals(listOf(0, 0), counts())
        editor.save(background = true)
        action.finish(emptyList(), true)
        assertEquals(listOf(1, 0), counts()); assertFalse(editor.session.dirty)
        assertContentEquals(bytes, fs.read(path) { readByteArray() })
        editor.replay(true); assertEquals(listOf(0, 0), counts())
    }

    @Test fun backgroundConflictOffersOnlyTheCurrentRegisteredCopy() {
        val bytes = fs.read(path) { readByteArray() }
        val replacement = documents / "replacement.xnote"
        fs.write(replacement) { write(bytes) }; fs.atomicMove(replacement, path)
        val action = begin(20.0)
        editor.save(background = true)
        assertTrue(store.pendingRecoveries().isEmpty())
        action.finish(listOf(sample(30.0)), false)
        val copy = assertNotNull(editor.session.registeredRecoveryCopy)
        assertEquals(store.pendingRecoveries().single().record.parent, copy.parent)
        assertTrue(fs.metadata(copy).isRegularFile); assertTrue(editor.warning!!.endsWith(copy.name))
        assertTrue(editor.canLeaveProtected); assertTrue(editor.session.dirty)
        assertContentEquals(bytes, fs.read(path) { readByteArray() })
    }

    private class HeldWorker : SaveWorker {
        val queued = mutableListOf<() -> Unit>()
        override fun <T> launch(work: () -> T, done: (T) -> Unit) { queued += { done(work()) } }
        fun runNext() = queued.removeAt(0)()
    }

    private fun heldEditor() = HeldWorker().also { held ->
        editor.releaseOwner()
        editor = InkEditor(opened(), held) { left = true }
    }

    @Test fun editsDuringAWriteStayUnsavedAndBackWaitsForThem() {
        val held = heldEditor()
        begin(10.0).finish(listOf(sample(20.0)), false)
        editor.save()
        assertTrue(editor.saving)
        begin(40.0).finish(listOf(sample(50.0)), false)
        editor.save(back = true)
        assertEquals(1, held.queued.size)
        held.runNext()
        assertFalse(left); assertTrue(editor.session.dirty); assertNull(editor.warning)
        opened().use { assertEquals(listOf(1, 0), it.note!!.pages.map { page -> page.items.size }) }
        assertTrue(editor.saving)
        held.runNext()
        assertTrue(left); assertFalse(editor.session.dirty); assertFalse(editor.saving)
        opened().use { assertEquals(listOf(2, 0), it.note!!.pages.map { page -> page.items.size }) }
    }

    @Test fun externalOpenWaitsForInputAndTheLatestSave() {
        val held = heldEditor()
        val stroke = begin(10.0)
        assertEquals(InkEditor.Replacement.WAIT, editor.prepareReplacement())
        assertTrue(editor.active)
        assertTrue(held.queued.isEmpty())
        stroke.finish(listOf(sample(20.0)), false)
        assertEquals(InkEditor.Replacement.WAIT, editor.prepareReplacement())
        begin(40.0).finish(listOf(sample(50.0)), false)
        held.runNext()
        assertEquals(InkEditor.Replacement.WAIT, editor.prepareReplacement())
        held.runNext()
        assertEquals(InkEditor.Replacement.READY, editor.prepareReplacement())
        opened().use { assertEquals(2, it.note!!.pages.first().items.size) }
    }

    @Test fun failedSaveBlocksExternalOpenAndPreservesRecovery() {
        begin(10.0).finish(listOf(sample(20.0)), false)
        fs.delete(path)
        assertEquals(InkEditor.Replacement.FAILED, editor.prepareReplacement())
        assertTrue(editor.session.dirty)
        assertNotNull(editor.warning)
        assertNotNull(editor.session.registeredRecoveryCopy)
    }

    @Test fun unexpectedSceneReleaseProtectsRecentChanges() {
        begin(10.0).finish(listOf(sample(20.0)), false)
        editor.releaseOwner()
        assertIs<LiteOpen.Opened>(store.restore(store.pendingRecoveries().single())).session.use {
            assertEquals(1, it.note!!.pages.first().items.size)
        }
    }

    @Test fun closingDuringAWriteRecoversLaterStrokes() {
        val held = heldEditor()
        begin(10.0).finish(listOf(sample(20.0)), false)
        editor.save()
        begin(40.0).finish(listOf(sample(50.0)), false)
        editor.releaseOwner()
        held.runNext()
        held.runNext()
        assertTrue(held.queued.isEmpty())
        assertIs<LiteOpen.Opened>(store.restore(store.pendingRecoveries().single())).session.use {
            assertEquals(2, it.note!!.pages.first().items.size)
        }
    }

    @Test fun closingDuringAWriteClosesTheDocumentAfterIt() {
        val held = heldEditor()
        begin(10.0).finish(listOf(sample(20.0)), false)
        editor.save()
        editor.releaseOwner()
        editor.session.markEdited()
        held.runNext()
        assertFailsWith<IllegalStateException> { editor.session.markEdited() }
        assertTrue(held.queued.isEmpty())
    }

    @Test fun customPencilBindingsRunUndoRedoAndToolSwitches() {
        val suite = "ink-prefs-${Uuids.random()}"
        val defaults = platform.Foundation.NSUserDefaults(suiteName = suite)
        try {
            val prefs = IosPreferencesState(defaults)
            prefs.updateDoubleTap("undo")
            prefs.updateSqueeze("redo")
            editor.releaseOwner()
            editor = InkEditor(opened(), SaveWorker.Inline, prefs = prefs) { left = true }

            begin(10.0).finish(listOf(sample(25.0)), false)
            assertEquals(listOf(1, 0), counts())

            editor.toggleReadingMode()
            editor.gesture(PencilGesture.DOUBLE_TAP, PencilPreferredAction.SWITCH_ERASER)
            editor.replay(true)
            editor.panels.pages.delete(listOf(editor.session.note!!.pages.first()))
            assertEquals(listOf(1, 0), counts())
            editor.toggleReadingMode()
            editor.gesture(PencilGesture.DOUBLE_TAP, PencilPreferredAction.SWITCH_ERASER)
            assertEquals(listOf(0, 0), counts())
            assertEquals(Tool.PEN, editor.tool)

            editor.gesture(PencilGesture.SQUEEZE, PencilPreferredAction.SHOW_COLOR_PALETTE)
            assertEquals(listOf(1, 0), counts())

            prefs.updateSqueeze("lasso")
            editor.gesture(PencilGesture.SQUEEZE, PencilPreferredAction.IGNORE)
            assertEquals(Tool.LASSO, editor.tool)
        } finally {
            defaults.removePersistentDomainForName(suite)
        }
    }

    @Test fun readOnlyEditorBlocksEditsAndLeavesWithoutWriting() {
        val original = fs.read(path) { readByteArray() }
        editor.releaseOwner()
        editor = InkEditor(opened(), SaveWorker.Inline, readOnly = true) { left = true }

        editor.select(Tool.ERASER)
        assertEquals(Tool.PEN, editor.tool)
        assertFailsWith<IllegalStateException> { editor.begin() }
        editor.save(back = true)
        assertTrue(left)
        assertContentEquals(original, fs.read(path) { readByteArray() })
    }

    @Test fun canvasSavePersistsLiveViewportWaypoint() {
        val canvasOpen = assertIs<LiteOpen.Opened>(store.create(documents, "Board", com.xnotes.storage.lite.LiteKind.CANVAS))
        val canvasPath = canvasOpen.session.path
        val expected = com.xnotes.core.infinite.CanvasViewport().apply {
            widthPx = 1000; heightPx = 800; zoom = 1.75; centerOn(240.0, -120.0)
        }.toWaypoint("view")
        val canvasEditor = InkEditor(canvasOpen.session, SaveWorker.Inline) {}
        try {
            canvasEditor.liveCanvasWaypoint = expected
            canvasEditor.session.markEdited()
            canvasEditor.save()
            assertFalse(canvasEditor.session.dirty)
        } finally {
            canvasEditor.releaseOwner()
        }
        assertIs<LiteOpen.Opened>(store.open(canvasPath)).session.use { reopened ->
            val wp = assertNotNull(reopened.canvas?.lastView)
            val restored = com.xnotes.core.infinite.CanvasViewport().apply { widthPx = 1000; heightPx = 800; apply(wp) }
            val before = com.xnotes.core.infinite.CanvasViewport().apply { widthPx = 1000; heightPx = 800; apply(expected) }
            assertEquals(before.scrollX, restored.scrollX, 1e-4)
            assertEquals(before.scrollY, restored.scrollY, 1e-4)
            assertEquals(before.zoom, restored.zoom, 1e-4)
        }
    }
    @Test fun rulerClampsCoalescedInkWithoutChangingForceTimingOrLettingPredictionsPullTheLineAcross() {
        val guide = editor.ruler
        guide.toggle()
        guide.layout(500.0, 300.0)
        guide.band.center = Pt(250.0, 100.0)
        val stroke = RulerStroke(guide, space)
        val first = sample(37.0).copy(rollAngle = 0.75, estimationIndex = 8L)
        assertEquals(first.copy(y = 44.0), stroke.apply(first))
        stroke.predict(listOf(sample(10.0), sample(150.0)))
        assertEquals(44.0, stroke.apply(sample(130.0)).y)
        assertEquals(10.0, stroke.apply(sample(10.0)).y)
        stroke.finish()
        assertNull(guide.measured)
        val action = begin(38.0)
        action.move(listOf(sample(43.0).copy(x = 47.0)), listOf(sample(12.0).copy(x = 62.0)))
        action.finish(listOf(sample(55.0).copy(x = 80.0)), false)
        val ink = assertIs<com.xnotes.core.model.Stroke>(editor.session.note!!.pages.first().items.single())
        assertTrue(ink.samples.all { kotlin.math.abs(it.y - 44.0) < 0.001 })
        assertNull(guide.measured)
        editor.replay(true)
        assertEquals(listOf(0, 0), counts())
    }

    @Test fun rulerNeverMeasuresOrWritesInkStartingInAGapOrLockedLayer() {
        editor.ruler.apply { toggle(); layout(500.0, 300.0); band.center = Pt(250.0, 100.0) }
        for (locked in listOf(true, false)) {
            val invalid = object : PageSpace by space {
                override fun pageAt(content: Pt) = if (locked) 0 else null
                override fun writable(page: Int) = false
            }
            val action = InkGesture(editor, invalid, pressure = false)
            action.begin(sample(40.0))
            action.move(listOf(sample(44.0).copy(x = 88.0)), emptyList())
            assertNull(editor.ruler.measured)
            action.finish(listOf(sample(52.0)), false)
            assertFalse(editor.active)
            assertEquals(listOf(0, 0), counts())
        }
    }

    @Test fun closingBeforeDelayedThumbnailWorkDoesNotAttachANewRenderer() {
        assertTrue(editor.tryAttachSurface())
        editor.releaseOwner()
        assertFalse(editor.tryAttachSurface())
        editor.releaseSurface()
        assertFalse(editor.tryAttachSurface())
    }
}
