package com.xnotes.iosapp

import androidx.compose.runtime.snapshots.Snapshot
import com.xnotes.pen.pencil.PencilGesture
import com.xnotes.pen.pencil.PencilPreferredAction
import com.xnotes.core.tools.Tool
import androidx.compose.ui.geometry.Offset
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.ShapeItem
import com.xnotes.core.model.Stroke
import com.xnotes.core.fill.DropAction
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.ToolConfig
import platform.Foundation.NSURL
import com.xnotes.kio.FileIdentity
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import okio.Path
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class WindowWorkspaceTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = root / "Documents"
    private val suite = Uuids.random()
    private val defaults = NSUserDefaults(suiteName = suite)
    private val prefs = IosPreferencesState(defaults)
    private val leases = DocumentLeases()
    private lateinit var library: LiteStore
    private lateinit var window: WindowWorkspace

    @BeforeTest fun create() {
        fs.createDirectories(docs)
        library = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
    }

    @AfterTest fun clean() {
        defaults.removePersistentDomainForName(suite)
        fs.deleteRecursively(root)
    }

    private fun file(name: String, kind: LiteKind = LiteKind.NOTE): Path {
        val opened = assertIs<LiteOpen.Opened>(library.create(docs, name, kind))
        return opened.session.use { it.path }
    }

    private var movedTo: Path? = null
    private fun CoroutineScope.workspace(name: String = "test", worker: SaveWorker = SaveWorker.Inline) =
        WindowWorkspace(name, this, prefs, library, defaults, docs, leases, worker, { movedTo },
            preload = TabPreloader(this, library) { 16L shl 20 }) {}

    private fun exercise(test: suspend CoroutineScope.() -> Unit) = runBlocking {
        window = workspace()
        try { test() } finally { window.close() }
    }

    private suspend fun CoroutineScope.finish() {
        coroutineContext.job.children.toList().joinAll()
        assertFalse(window.busy)
    }

    private suspend fun CoroutineScope.open(path: Path) {
        window.open(window.focused, path)
        finish()
        assertEquals(path, window.focused.path)
    }

    @Test fun droppedPdfSurvivesProviderCleanupAndInvalidFileKeepsCurrentNote() = exercise {
        val source = testPagePdf(root, "provider")
        val copy = snapshotDroppedPdf(source, root / "cache")
        fs.delete(source)
        window.droppedPdf(copy, "课程 1.2")
        fs.delete(copy)
        val path = docs / "课程 1.2.xnote"
        assertEquals(path, window.focused.path)
        val editor = assertNotNull(window.focused.editor)
        assertTrue(editor.session.note!!.hasPdf)
        fs.write(copy) { writeUtf8("invalid") }
        window.droppedPdf(copy, "bad.pdf")
        assertSame(editor, window.focused.editor)
        assertFalse(fs.exists(docs / "bad.xnote"))
        assertFalse(window.busy)
    }

    @Test fun onlyTwoHiddenTabsArePreparedAndHandedOffOnce() = exercise {
        val files = listOf(file("First"), file("Second", LiteKind.CANVAS), file("Third"), file("Fourth"))
        val refs = files.map { path ->
            open(path)
            window.focused.file!!
        }
        finish()
        val cache = window.preload
        assertNull(cache.take(refs.first()))
        assertNull(cache.take(refs.last()))
        assertNotNull(cache.take(refs[1])).use { cached ->
            assertNotNull(cached.opened.session.canvas)
            assertNull(cache.take(refs[1]))
        }
        val paths = fs.list(root / "Private").filter { it.name.startsWith("assets-") }
        window.changeTabs(window.tabs.strip.select(window.tabs.keyOf(files[2])!!))
        finish()
        val session = window.focused.editor!!.session
        assertEquals(files[2], session.path)
        assertTrue(session.pageAssets in paths, "Switching must adopt the independent decode, not open a third copy")
        assertNull(cache.take(refs[2]))
    }

    @Test fun stalePreloadCannotHideANewerSaveOrReplaceADifferentDocument() = exercise {
        val a = file("A")
        val b = file("B")
        open(a)
        open(b)
        finish()
        assertIs<LiteOpen.Opened>(library.open(a)).session.use {
            it.note!!.pages.first().width = 742.0
            it.markEdited()
            assertEquals(LiteSave.Saved, it.save())
        }
        fun selectA() = window.changeTabs(window.tabs.strip.select(window.tabs.keyOf(a)!!))
        selectA()
        finish()
        assertEquals(742.0, window.focused.editor!!.session.note!!.pages.first().width)
        open(b)
        finish()
        fs.atomicMove(a, root / "Original")
        assertEquals(a, file("A"))
        selectA()
        finish()
        assertEquals(b, window.focused.path)
    }

    @Test fun closingMovingDisablingAndMemoryWarningsReleasePreloadedTabs() = exercise {
        val a = file("A")
        val b = file("B")
        open(a)
        val first = window.focused.file!!
        open(b)
        finish()
        platform.Foundation.NSNotificationCenter.defaultCenter.postNotificationName(
            platform.UIKit.UIApplicationDidReceiveMemoryWarningNotification, null)
        assertNull(window.preload.take(first))
        window.syncTabs()
        finish()
        window.closeTabs(listOf(window.tabs.keyOf(a)!!))
        assertNull(window.preload.take(first))
        open(a)
        open(b)
        finish()
        leases.followMove(a, docs / "Moved.xnote")
        assertNull(window.preload.take(first))
        open(a)
        open(b)
        prefs.updateTabs(false)
        window.syncTabs()
        finish()
        assertNull(window.preload.take(first))
    }

    @Test fun renamingABackgroundTabKeepsBothViewsHistoryAndTheWritingLease() = exercise {
        val a = file("First")
        val b = file("Second")
        open(a)
        open(b)
        val key = window.tabs.keyOf(a)!!
        var target: FileTab? = null
        window.requestRename(key) { target = it }
        finish()
        assertEquals(a, target?.path)
        val writer = window.focused.editor!!
        window.duplicateView(window.focused)
        finish()
        val reader = window.focused.editor!!
        assertTrue(reader.readOnly)
        writer.panels.add()
        assertEquals(1, writer.pageIndex())
        var problem: String? = "pending"
        window.renameTab(target!!, "Renamed.xnote") { problem = it }
        finish()
        assertNull(problem)
        val renamed = docs / "Renamed.xnote"
        assertEquals(listOf(renamed, renamed), window.panes.map { it.path })
        assertSame(writer, window.panes.first().editor)
        assertSame(reader, window.panes.last().editor)
        assertEquals(renamed.name, reader.fileName)
        assertEquals(renamed.name, writer.fileName)
        assertEquals(1, writer.pageIndex())
        assertTrue(writer.session.sourceIsCurrent())
        assertFalse(leases.inUse(a))
        assertTrue(leases.inUse(renamed))
        assertFalse(leases.acquire("third", renamed).writable)
        assertEquals(key, window.tabs.keyOf(renamed))
        assertEquals(listOf(renamed, b), DocumentTabs("test", defaults, docs).open.map { it.path })
        assertEquals(renamed, LastPresentationStore(defaults, docs).load("test")?.path)
        assertTrue(window.panes.all { it.home.recents.first().path == renamed })
        writer.replay(undo = true)
        writer.save()
        finish()
        assertFalse(fs.exists(a))
        assertIs<LiteOpen.Opened>(library.open(renamed)).session.use {
            assertEquals(target!!.id, it.documentId)
            assertEquals(1, it.note!!.pages.size)
        }
    }

    @Test fun tabRenameRejectsConflictsBusyInputAndReplacedFiles() = exercise {
        val a = file("A", LiteKind.CANVAS)
        val b = file("B", LiteKind.CANVAS)
        open(a)
        val tab = window.focused.file!!
        val editor = window.focused.editor!!
        var problem: String? = null
        window.renameTab(tab, b.name) { problem = it }
        finish()
        assertNotNull(problem)
        assertEquals(a, editor.session.path)
        editor.begin()
        problem = null
        window.renameTab(tab, "New") { problem = it }
        assertNotNull(problem)
        editor.end(null, true)
        fs.atomicMove(a, root / "backup")
        assertEquals(a, file("A", LiteKind.CANVAS))
        problem = null
        window.renameTab(tab, "New") { problem = it }
        finish()
        assertNotNull(problem)
        assertSame(editor, window.focused.editor)
        assertEquals(tab, window.tabs[window.tabs.keyOf(a)!!])
        assertEquals(setOf(a, b), fs.list(docs).filter { it.name.endsWith(".xcanvas") }.toSet())
    }

    @Test fun tabDropUsesTheRealDividerAndPreservesEditorsWhenSwappingOrReplacingOneSide() = exercise {
        val a = file("A")
        val b = file("B", LiteKind.CANVAS)
        val c = file("C")
        open(a)
        open(b)
        open(c)
        val bounds = androidx.compose.ui.geometry.Rect(120f, 150f, 1120f, 750f)
        val prior = window.focused.editor!!
        fun target(file: Path, point: Offset, half: Boolean = false) = window.tabs.strip.landing(
            window.tabs.keyOf(file)!!, half, point, bounds, window.stacked, window.ratio,
        )
        window.ratio = 0.72f
        assertNull(target(a, Offset(110f, 200f)))
        assertNull(target(a, Offset(800f, 149f)))
        val opening = assertNotNull(target(a, Offset(680f, 400f)))
        assertEquals(TabDrop.OPEN, opening.action)
        assertEquals(0.5f, opening.fraction)
        val backup = root / "missing"
        fs.atomicMove(a, backup)
        window.dropTab(opening)
        finish()
        assertSame(prior, window.panes.single().editor)
        assertEquals(0.72f, window.ratio)
        fs.atomicMove(backup, a)
        window.dropTab(opening)
        finish()
        assertEquals(listOf(c, a), window.panes.map { it.path })
        assertEquals(0.5f, window.ratio)
        window.ratio = 0.72f
        val other = window.panes.last().editor!!
        val firstSide = Offset(780f, 400f)
        assertNull(target(a, firstSide)) // Dragging a whole group never splits it.
        assertNull(target(c, firstSide, half = true))
        val swap = assertNotNull(target(a, firstSide, half = true))
        assertEquals(TabDrop.SWAP, swap.action)
        assertEquals(0.72f, swap.fraction)
        prior.begin()
        window.dropTab(swap)
        assertSame(prior, window.panes.first().editor)
        prior.end(null, true)
        window.dropTab(swap)
        assertSame(prior, window.panes.last().editor)
        assertSame(other, window.panes.first().editor)
        assertSame(other, window.focused.editor)
        window.rotate()
        val replacement = assertNotNull(target(b, Offset(220f, 650f)))
        assertEquals(TabDrop.REPLACE, replacement.action)
        assertTrue(replacement.sideB)
        window.dropTab(replacement)
        finish()
        assertEquals(listOf(a, b), window.panes.map { it.path })
        assertSame(other, window.panes.first().editor)
        assertEquals(0.72f, window.ratio)
        assertTrue(c in window.tabs.open.map { it.path })
        window.dropTab(swap)
        assertEquals(listOf(a, b), window.panes.map { it.path })
    }

    @Test fun openingAnExistingTabFromFilesRestoresItsPairAndUsesTheChosenSide() = exercise {
        val note = file("Note")
        val canvas = file("Sketch", LiteKind.CANVAS)
        val third = file("Another")
        open(note)
        window.openSide()
        open(canvas)
        window.homeAll()
        finish()
        open(third)
        window.incoming(NSURL.fileURLWithPath(canvas.toString()))
        finish()
        assertEquals(listOf(note, canvas), window.panes.map { it.path })
        assertEquals(canvas, window.focused.path)
        assertEquals(3, window.tabs.open.size)
        window.homeAll()
        finish()
        fs.delete(note)
        window.incoming(NSURL.fileURLWithPath(canvas.toString()))
        finish()
        assertEquals(canvas, window.panes.single().path)
    }

    @Test fun renamingToAStaleTabsNameRetainsTheCurrentFileAndItsPair() = exercise {
        val stale = file("Old")
        val kept = file("Kept")
        val current = file("Current")
        open(stale)
        open(kept)
        window.openSide()
        open(current)
        val editor = window.focused.editor
        val tab = window.focused.file!!
        val key = window.tabs.keyOf(current)!!
        fs.delete(stale)
        var error: String? = "pending"
        window.renameTab(tab, stale.name) { error = it }
        finish()
        assertNull(error)
        assertEquals(listOf(kept, stale), window.tabs.open.map { it.path })
        assertSame(editor, window.focused.editor)
        assertEquals(key, window.tabs.strip.current)
        assertEquals(key, window.tabs.strip.mateOf(window.tabs.keyOf(kept)!!))
        assertEquals(tab.id, window.tabs[key]?.id)
        assertEquals(stale, window.tabs[key]?.path)
    }

    @Test fun pencilShortcutsOnlyReachTheFocusedDocument() = exercise {
        open(file("A"))
        val first = assertNotNull(window.focused.editor)
        window.openSide()
        open(file("B", LiteKind.CANVAS))
        val second = assertNotNull(window.focused.editor)
        prefs.updateDoubleTap("toggle_eraser")
        prefs.updateSqueeze("lasso")
        fun broadcast(event: PencilGesture) {
            listOf(first, second).forEach { it.gesture(event, PencilPreferredAction.IGNORE) }
        }
        broadcast(PencilGesture.DOUBLE_TAP)
        assertEquals(Tool.PEN, first.tool)
        assertEquals(Tool.ERASER, second.tool)
        window.focus(window.panes.first())
        broadcast(PencilGesture.SQUEEZE)
        assertEquals(Tool.LASSO, first.tool)
        assertEquals(Tool.ERASER, second.tool)
    }

    @Test fun splitKeepsViewsAcrossSwapRotateAndFocusAndExitKeepsBothTabs() = exercise {
        val a = file("A")
        val b = file("B", LiteKind.CANVAS)
        open(a)
        val first = window.focused.editor
        window.openSide()
        open(b)
        val second = window.focused.editor
        assertTrue(window.singleBar)
        assertEquals(listOf(a, b), window.panes.map { it.path })
        assertTrue(window.tabs.strip.split)
        window.focus(window.panes.first())
        assertEquals(a, window.tabs[window.tabs.strip.current!!]?.path)
        window.swap()
        window.rotate()
        assertFalse(window.singleBar)
        assertSame(first, window.focused.editor)
        assertSame(second, window.panes.first().editor)
        window.keep(window.focused)
        finish()
        assertSame(first, window.focused.editor)
        assertFalse(window.split)
        assertFalse(window.tabs.strip.split)
        assertEquals(listOf(a, b), window.tabs.open.map { it.path })
        assertFalse(leases.inUse(b))
        assertTrue(leases.inUse(docs))
    }

    @Test fun switchingPreservesPairsAndFailedSecondOpenKeepsTheCurrentEditor() = exercise {
        val a = file("First")
        val b = file("Second")
        val c = file("Third")
        open(a)
        window.openSide()
        open(b)
        window.homeAll()
        finish()
        open(c)
        val initial = window.focused.editor
        val pair = window.tabs.strip.select(window.tabs.keyOf(a)!!)
        val backup = root / "backup"
        fs.atomicMove(b, backup)
        file("Second")
        window.changeTabs(pair)
        finish()
        assertSame(initial, window.focused.editor)
        assertFalse(leases.inUse(a))
        fs.atomicMove(backup, b)
        window.changeTabs(pair)
        finish()
        assertEquals(listOf(a, b), window.panes.map { it.path })
        window.closeTabs(listOf(window.tabs.keyOf(a)!!))
        finish()
        assertEquals(b, window.panes.single().path)
        assertNull(window.tabs.keyOf(a))
        assertEquals(a, window.tabs.closed.single().path)
    }

    @Test fun closingSkipsStaleNeighboursAndReopeningDrainsStaleHistory() = exercise {
        val a = file("A")
        val b = file("B")
        val c = file("C")
        open(a)
        open(b)
        open(c)
        open(a)
        fs.delete(b)
        window.closeTabs(listOf(window.tabs.keyOf(a)!!))
        finish()
        assertEquals(c, window.focused.path)
        window.closeTabs(listOf(window.tabs.keyOf(b)!!))
        assertEquals(b, window.tabs.closed.first().path)
        window.reopen()
        finish()
        assertEquals(a, window.focused.path)
        assertTrue(window.tabs.closed.isEmpty())
        fs.delete(c)
        window.closeTabs(listOf(window.tabs.keyOf(a)!!))
        finish()
        assertNull(window.focused.editor)
        window.closeTabs(listOf(window.tabs.keyOf(c)!!))
        fs.delete(a)
        window.reopen()
        finish()
        assertTrue(window.tabs.closed.isEmpty())
        assertNull(window.focused.editor)
    }

    @Test fun homeReopensTheRememberedPageAndRestartRestoresNotesButOnlyFirstWithCanvas() = exercise {
        val a = file("Note")
        val b = file("Paper")
        val c = file("Canvas", LiteKind.CANVAS)
        assertIs<LiteOpen.Opened>(library.open(a)).session.use {
            it.note!!.addPage(300.0, 500.0)
            it.markEdited()
            assertIs<LiteSave.Saved>(it.beginSave()!!.run())
        }
        open(a)
        window.focused.editor!!.let { it.panels.page = it.session.note!!.pages.last() }
        window.homeAll()
        finish()
        open(a)
        assertEquals(1, window.focused.editor!!.pageIndex())
        window.openSide()
        open(b)
        window.close()
        window = workspace()
        window.restore()
        finish()
        assertEquals(listOf(a, b), window.panes.map { it.path })
        assertEquals(1, window.panes.first().editor!!.pageIndex())
        window.open(window.panes.last(), c)
        finish()
        window.close()
        window = workspace()
        window.restore()
        finish()
        assertEquals(a, window.panes.single().path)
    }

    @Test fun switchingAwayFromTwoViewsOfTheSameFileRemembersTheFocusedPage() = exercise {
        val b = file("B")
        val a = file("A")
        open(b)
        open(a)
        window.focused.editor!!.panels.add()
        window.duplicateView(window.focused)
        finish()
        val writer = window.panes.first()
        val reader = window.panes.last().editor!!
        reader.panels.page = reader.session.note!!.pages.first()
        window.focus(writer)
        assertEquals(1, writer.editor!!.pageIndex())
        assertEquals(0, reader.pageIndex())
        window.changeTabs(window.tabs.strip.select(window.tabs.keyOf(b)!!))
        finish()
        assertEquals(b, window.focused.path)
        window.changeTabs(window.tabs.strip.select(window.tabs.keyOf(a)!!))
        finish()
        assertEquals(1, window.panes.single().editor!!.pageIndex())
    }

    @Test fun workspaceSwitchWaitsForAllScenesAndRetainsTheirReopenRecords() = exercise {
        val first = file("First")
        val second = file("Second")
        val third = file("Third")
        window.openPair(window.focused, first, second)
        finish()
        val other = workspace("other")
        try {
            other.open(other.focused, third)
            finish()
            val editor = other.focused.editor!!
            editor.begin()
            val switching = async(start = CoroutineStart.UNDISPATCHED) { closeWorkspaceWindows(setOf(window, other)) }
            assertFalse(switching.isCompleted)
            for (pane in window.panes) pane.editor!!.panels.add()
            editor.end(null, false)
            Snapshot.sendApplyNotifications()
            assertTrue(switching.await())
            assertFalse(listOf(first, second, third).any(leases::inUse))
            val last = LastPresentationStore(defaults, docs)
            assertEquals(first, last.load("test")?.path)
            assertEquals(second, last.load("test.secondary")?.path)
            assertEquals(third, last.load("other")?.path)
            for (path in listOf(first, second)) {
                assertIs<LiteOpen.Opened>(library.open(path)).session.use { assertEquals(2, it.note!!.pages.size) }
            }
        } finally { other.close() }
    }

    @Test fun workspaceSwitchLeavesEveryPaneAndLeaseOnSaveConflict() = exercise {
        val a = file("First")
        val b = file("Second")
        window.openPair(window.focused, a, b)
        finish()
        val editors = window.panes.map { it.editor!! }
        editors.last().panels.add()
        fs.atomicMove(file("Replacement"), b)
        assertFalse(closeWorkspaceWindows(setOf(window)))
        assertNotNull(editors.last().warning)
        assertEquals(editors, window.panes.map { it.editor })
        assertTrue(leases.inUse(a) && leases.inUse(b))
        assertEquals(b, library.pendingRecoveries().single().original)
    }

    @Test fun duplicateReferenceNeverWritesConcurrentlyAndCanTakeOverAfterOriginalCloses() = exercise {
        val a = file("A")
        open(a)
        window.duplicateView(window.focused)
        finish()
        val reference = window.panes.last()
        assertTrue(reference.editor!!.readOnly)
        window.keep(reference)
        finish()
        window.promote(reference)
        finish()
        assertFalse(window.focused.editor!!.readOnly)
        assertEquals(a, window.focused.path)
    }

    @Test fun replacingAFileDuringSaveDoesNotGrantASecondWriter() {
        val note = docs / "a.xnote"
        val alias = docs / "alias.xnote"
        var inode = 10L
        val writers = DocumentLeases { if (it == note || it == alias) FileIdentity(1L, inode) else null }
        val first = writers.acquire("a", note)
        inode++
        assertFalse(writers.acquire("b", note).writable)
        assertFalse(writers.acquire("b", alias).writable)
        first.close()
        assertTrue(writers.acquire("b", alias).writable)
    }
    @Test fun tapsRespectInputAndCanToggleBackToTheEraserOrUndoOnlyWhenIdle() = exercise {
        open(file("Tap"))
        val editor = window.focused.editor!!
        prefs.updateTap(2, FingerAction.ERASER)
        prefs.updateTap(3, FingerAction.LASSO)
        prefs.updateTap(4, FingerAction.TABS)
        editor.fingerTap(2)
        assertEquals(Tool.ERASER, editor.tool)
        editor.fingerTap(3)
        editor.fingerTap(3)
        assertEquals(Tool.ERASER, editor.tool)
        editor.begin()
        editor.fingerTap(3)
        editor.fingerTap(4)
        window.openSide()
        assertFalse(window.split)
        assertFalse(window.tabs.hidden)
        assertEquals(Tool.ERASER, editor.tool)
        editor.end(null, true)
        editor.fingerTap(4)
        assertTrue(window.tabs.hidden)
        editor.toggleReadingMode()
        editor.fingerTap(3)
        assertEquals(Tool.ERASER, editor.tool)
    }

    private class WaitForWrite : SaveWorker {
        lateinit var flush: () -> Unit
        override fun <T> launch(work: () -> T, done: (T) -> Unit) {
            flush = { done(work()) }
        }
    }

    @Test fun closedWindowKeepsWriteOwnershipUntilSavingOrProtectingFinishes() = exercise {
        for (saving in listOf(true, false)) {
            val worker = WaitForWrite()
            val writer = workspace("writer", worker)
            val a = file("Shared-$saving")
            writer.open(writer.focused, a)
            finish()
            val editor = writer.focused.editor!!
            open(a)
            val reference = window.focused
            assertTrue(reference.editor!!.readOnly)
            editor.session.note!!.addPage(200.0, 200.0)
            editor.session.markEdited()
            if (saving) editor.save()
            writer.close()
            assertTrue(leases.inUse(a))
            window.promote(reference)
            finish()
            assertSame(reference, window.focused)
            worker.flush()
            assertFalse(leases.inUse(a))
            window.promote(reference)
            finish()
            val next = window.focused.editor!!
            assertEquals(!saving, next.readOnly)
            if (saving) assertEquals(2, next.session.note!!.pages.size)
            else assertTrue(library.pendingRecoveries().any { it.original == a })
            window.homeAll()
            finish()
        }
    }

    @Test fun movedTabMergesWithExistingDestinationAndSiblingScenesFollowRenames() = exercise {
        val a = file("Original")
        val b = docs / "Moved.xnote"
        open(a)
        window.homeAll()
        finish()
        val original = window.tabs.keyOf(a)!!
        fs.atomicMove(a, b)
        movedTo = b
        open(b)
        val owner = window.focused.editor
        window.changeTabs(window.tabs.strip.select(original))
        finish()
        assertSame(owner, window.focused.editor)
        assertFalse(window.focused.editor!!.readOnly)
        assertEquals(b, window.focused.path)
        assertEquals(listOf(b), window.tabs.open.map { it.path })
        window.homeAll()
        finish()
        val other = workspace("other")
        try {
            other.open(other.focused, b)
            finish()
            other.homeAll()
            finish()
            fs.atomicMove(b, a)
            other.focused.home.followMove(b, a)
            assertEquals(a, window.tabs.open.single().path)
            assertEquals(a, other.tabs.open.single().path)
            other.focused.home.followMove(a, null)
            assertTrue(window.tabs.open.isEmpty())
        } finally { other.close() }
    }

    @Test fun selectingFromHomeOrFilesOpensActualDocumentEvenWhenTheOldPairOrIdentityIsGone() = exercise {
        val a = file("Report")
        val b = file("Appendix")
        open(a)
        val old = window.focused.file!!.id
        window.openSide()
        open(b)
        window.homeAll()
        finish()
        fs.delete(b)
        open(a)
        assertFalse(window.split)
        window.homeAll()
        finish()
        fs.delete(a)
        assertEquals(a, file("Report"))
        window.incoming(NSURL.fileURLWithPath(a.toString()))
        finish()
        val replacement = window.focused.file!!
        assertEquals(a, replacement.path)
        assertNotEquals(old, replacement.id)
        window.homeAll()
        finish()
        fs.delete(a)
        file("Report")
        open(a)
        assertNotEquals(replacement.id, window.focused.file!!.id)
    }

    @Test fun backgroundReorderingNeverClosesTheSecondViewAndWriterSurvivesJoiningANewPair() = exercise {
        val b = file("B")
        val c = file("C")
        open(b)
        open(c)
        open(file("A"))
        val writer = window.focused.editor!!
        val id = window.tabs.keyOf(b)!!
        window.openSide()
        val home = window.focused
        window.changeTabs(window.tabs.strip.moveUnit(id, 2))
        assertSame(home, window.focused)
        assertTrue(window.split)
        window.keep(window.panes.first())
        finish()
        window.duplicateView(window.focused)
        finish()
        window.swap()
        val pair = window.panes
        window.changeTabs(window.tabs.strip.moveUnit(id, 0))
        finish()
        assertEquals(pair, window.panes)
        window.changeTabs(window.tabs.strip.join(id, true))
        finish()
        assertSame(writer, window.panes.first().editor)
        assertFalse(writer.readOnly)
        assertEquals(b, window.panes.last().path)
    }

    @Test fun pendingRecoveryInEitherPaneLeavesHomeVisibleOnRestart() = exercise {
        val a = file("Primary")
        val b = file("Secondary")
        open(a)
        window.openSide()
        open(b)
        window.focused.editor!!.session.markEdited()
        window.close()
        assertEquals(b, library.pendingRecoveries().single().original)
        window = workspace()
        window.restore()
        finish()
        assertFalse(window.hasDocument)
    }

    @Test fun changingFilesWaitsForTheStrokeAndSaveConflictsKeepTheWorkspaceIntact() = exercise {
        val b = file("Other")
        open(b)
        val a = file("Edited")
        open(a)
        val original = window.focused.editor!!
        val id = window.tabs.keyOf(b)!!
        original.begin()
        window.changeTabs(window.tabs.strip.select(id))
        assertTrue(window.busy)
        assertTrue(original.active)
        val conflict = file("New")
        fs.atomicMove(conflict, a)
        original.session.markEdited()
        original.end(null, false)
        Snapshot.sendApplyNotifications()
        finish()
        assertSame(original, window.focused.editor)
        assertNotNull(original.warning)
        assertFalse(leases.inUse(b))
        window.closeTabs(listOf(window.tabs.keyOf(a)!!))
        finish()
        assertSame(original, window.focused.editor)
        window.homeAll()
        finish()
        assertSame(original, window.focused.editor)
    }
    @Test fun trayStaysReachableWhenTabsAreTurnedOffOrReaderIsOpen() = exercise {
        open(file("Old"))
        val a = file("Current")
        open(a)
        prefs.updateTabs(false)
        assertSame(window.focused.editor, window.trayHost)
        window.focused.editor!!.toggleReadingMode()
        assertSame(window.focused.editor, window.trayHost)
        window.focused.editor!!.toggleReadingMode()
        window.tray.toggle(com.xnotes.core.tray.TrayItem.TIMER)
        window.tray.startTimer()
        prefs.updateTabs(false)
        window.syncTabs()
        assertTrue(window.showTray)
        assertFalse(window.showTabs)
        assertEquals(a, window.tabs.open.single().path)
        window.focused.editor!!.toggleReadingMode()
        assertTrue(window.showTray)
        assertEquals(com.xnotes.core.tray.Run.RUNNING, window.tray.timer.run)
        window.tray.preferencesOpen = true
        window.homeAll()
        finish()
        assertFalse(window.tray.preferencesOpen)
        assertFalse(window.showTray)
    }
    private fun InkEditor.place(left: Float) {
        dropBounds = androidx.compose.ui.geometry.Rect(left, 120f, left + 480f, 600f)
        dropSpace = object : InkSpace {
            override val origin = Pt.ZERO
            override val density = 2.0
            override val zoom = 1.0
            override fun paper(page: Int) = if (session.note == null) null else Rect(0.0, 0.0, 240.0, 240.0)
            override fun pageAt(content: Pt) = 0
            override fun hasPage(page: Int) = page == 0
            override fun writable(page: Int) = (session.canvas?.layers ?: session.note!!.pages.first().layers).writable
            override fun toPage(page: Int, content: Pt) = content
            override fun fromPage(page: Int, local: Pt) = local
            override fun night(page: Int) = false
        }
    }

    private val blue = Rgba(44, 99, 222)
    private fun rectangle() = ShapeItem(ShapeKind.RECTANGLE, Pt(25.0, 25.0), Pt(175.0, 175.0), black, 3.0)

    @Test fun swatchUsesActualPaneAndOneHistoryStepAndAPreviewNeverMutatesInk() = exercise {
        open(file("Sheet"))
        val left = window.focused.editor!!
        val leftShape = rectangle()
        left.place(0f)
        left.session.note!!.pages.first().items.add(leftShape)
        window.openSide()
        open(file("Board", LiteKind.CANVAS))
        val right = window.focused.editor!!
        val rightShape = rectangle()
        right.place(500f)
        right.session.canvas!!.add(rightShape)
        var transfer = assertNotNull(window.colors.begin(blue))
        transfer.move(Offset(200f, 320f))
        transfer.move(Offset(700f, 320f), final = true)
        finish()
        assertNull(leftShape.fillRgba)
        assertEquals(blue, rightShape.fillRgba)
        right.replay(true)
        assertNull(rightShape.fillRgba)
        assertFalse(right.canUndo)
        right.replay(false)
        assertEquals(blue, rightShape.fillRgba)
        transfer = assertNotNull(window.colors.begin(blue))
        transfer.move(Offset(50f, 320f), final = true)
        finish()
        assertSame(left, window.focused.editor)
        assertEquals(blue, leftShape.strokeRgba)
        left.replay(true)
        assertEquals(black, leftShape.strokeRgba)
        transfer = assertNotNull(window.colors.begin(blue))
        transfer.move(Offset(200f, 320f))
        transfer.cancel()
        finish()
        assertNull(leftShape.fillRgba)
        assertFalse(left.canUndo || left.active)
        left.session.note!!.pages.first().layers.run { update(activeId) { it.copy(locked = true) } }
        transfer = assertNotNull(window.colors.begin(blue))
        transfer.move(Offset(200f, 320f), final = true)
        finish()
        assertNull(leftShape.fillRgba)
        assertFalse(left.canUndo || left.active)
    }

    @Test fun lockedEdgesEncloseAndObscureWithoutBecomingEditable() = exercise {
        for (kind in listOf(LiteKind.NOTE, LiteKind.CANVAS)) {
            open(file("Locked-$kind", kind))
            val model = window.focused.editor!!
            val canvas = model.session.canvas
            val page = model.session.note?.pages?.first()
            val back = rectangle()
            val locked = rectangle().also { it.locked = true; it.fillRgba = black }
            for (item in listOf(back, locked)) if (canvas != null) canvas.add(item) else page!!.items.add(item)
            fun edit() = ColorDropEdit(model, 0, Rect(0.0, 0.0, 240.0, 240.0), 1.0, 2.0)
            assertFalse(edit().decide(Pt(25.0, 55.0), blue) is DropAction.Recolour)
            back.locked = true
            val drop = edit()
            val decision = assertIs<DropAction.AddFill>(drop.decide(Pt(80.0, 80.0), blue))
            assertNotNull(decision.above)
            val change = assertNotNull(drop.command(decision, blue))
            change.redo()
            fun items() = canvas?.items ?: page!!.items
            assertSame(decision.fill, items().last())
            assertEquals(black, locked.fillRgba)
            assertEquals(black, locked.strokeRgba)
            change.undo()
            assertEquals(2, items().size)
            model.place(0f)
            val pos = assertNotNull(model.dropSpace!!.dropPosition(Offset(200f, 320f), model.dropBounds, 0f))
            val first = assertNotNull(drop.hint(pos, blue, { false }, { false }))
            assertSame(first, drop.hint(pos.copy(at = Pt(60.0, 60.0)), blue, { false }, { false }))
            assertNotNull(drop.hint(pos, blue, { false }, { false }))
        }
    }

    @Test fun aWorkspaceLayoutChangeDiscardsPendingColourPreviews() = exercise {
        open(file("First"))
        val editor = window.focused.editor!!
        editor.place(0f)
        editor.session.note!!.pages.first().items.add(rectangle())
        fun drag() {
            assertNotNull(window.colors.begin(blue)).move(Offset(50f, 320f))
            assertNotNull(window.colors.pointer)
        }
        drag()
        window.openSide()
        assertNull(window.colors.pointer)
        drag()
        window.rotate()
        assertNull(window.colors.pointer)
        drag()
        window.swap()
        finish()
        assertNull(window.colors.preview)
        assertNull(window.colors.pointer)
        assertFalse(editor.canUndo)
    }

    @Test fun aFillWithItsBoundaryErasedStillPreviewsItsNewColour() = exercise {
        open(file("Free fill"))
        val editor = window.focused.editor!!
        editor.place(0f)
        val fill = ShapeItem.fill(listOf(listOf(Pt(20.0, 20.0), Pt(210.0, 20.0), Pt(210.0, 210.0), Pt(20.0, 210.0))), black)
        editor.session.note!!.pages.first().items.add(fill)
        val pos = assertNotNull(editor.dropSpace!!.dropPosition(Offset(200f, 320f), editor.dropBounds, 0f))
        val edit = ColorDropEdit(editor, 0, pos.area, 1.0, 2.0)
        assertNotNull(edit.hint(pos, blue, { false }, { false }))
        assertIs<DropAction.Refill>(edit.decide(pos.at, blue))
        assertEquals(black, fill.fillRgba)
    }

    @Test fun oldSwatchCannotCancelOrReplaceAnotherDragAfterRelayout() = exercise {
        open(file("Colours"))
        val editor = window.focused.editor!!
        editor.place(0f)
        val shape = rectangle()
        editor.session.note!!.pages.first().items.add(shape)
        val stale = assertNotNull(window.colors.begin(black))
        stale.move(Offset(200f, 320f))
        window.openSide()
        val current = assertNotNull(window.colors.begin(blue))
        current.move(Offset(200f, 320f))
        stale.move(Offset.Zero, final = true)
        stale.cancel()
        assertEquals(Offset(200f, 320f), window.colors.pointer)
        current.move(Offset(200f, 320f), final = true)
        assertTrue(editor.active)
        stale.move(Offset.Zero)
        current.move(Offset.Zero)
        current.cancel()
        val submitted = coroutineContext.job.children.toList()
        withTimeout(5_000) { submitted.joinAll() }
        assertFalse(editor.active)
        assertEquals(blue, shape.fillRgba)
        assertTrue(editor.canUndo)
    }

    @Test fun reopeningAnUpdatedDocumentReplacesStaleContentsAndKeepsOneWriter() = exercise {
        prefs.updateTabs(false)
        val path = file("Updated")
        open(path)
        val initial = window.focused.editor!!
        assertTrue(initial.tryAttachSurface())
        try {
            assertIs<LiteOpen.Opened>(library.open(path)).session.use {
                it.note!!.addPage(600.0, 700.0)
                it.markEdited()
                assertIs<LiteSave.Saved>(it.beginSave()!!.run())
            }
            open(path)
            val fresh = assertNotNull(window.focused.editor)
            assertNotSame(initial, fresh)
            assertEquals(2, fresh.session.note!!.pages.size)
            assertFalse(fresh.readOnly)
            assertFalse(leases.isEditedElsewhere(window.focused.owner, path))
        } finally { initial.releaseSurface() }
        assertTrue(leases.isEditedElsewhere("another scene", path))
        window.homeAll()
        finish()
        assertFalse(leases.inUse(path))
    }

    @Test fun duplicateViewWaitsIfAPencilStrokeStartsWhileTheCopyIsOpening() = exercise {
        open(file("Duplicate"))
        val original = window.focused
        val editor = original.editor!!
        window.duplicateView(original)
        editor.begin()
        yield()
        assertTrue(window.busy)
        assertFalse(window.split)
        editor.end(null, false)
        Snapshot.sendApplyNotifications()
        finish()
        assertTrue(window.split)
        assertSame(editor, window.panes.first().editor)
        assertTrue(window.panes.last().editor!!.readOnly)
    }

    @Test fun freehandFillsStayOnTheActiveLayerAndOutdatedProbesCannotWriteOtherLayers() = exercise {
        for (kind in listOf(LiteKind.NOTE, LiteKind.CANVAS)) {
            open(file("Fill-$kind", kind))
            val model = window.focused.editor!!
            val canvas = model.session.canvas
            val page = model.session.note?.pages?.first()
            val layers = canvas?.layers ?: page!!.layers
            val originalLayer = layers.activeId
            val inkLayer = layers.create("Lines")
            val path = listOf(Pt(30.0, 30.0), Pt(180.0, 30.0), Pt(180.0, 180.0), Pt(30.0, 180.0), Pt(30.0, 30.0), Pt(60.0, 30.0))
            val samples = path.zipWithNext().flatMap { (start, end) -> (0..75).map {
                val p = start + (end - start) * (it / 75.0)
                Sample(p.x, p.y, 1.0)
            } }
            val ink = Stroke(Tool.PEN, ToolConfig(baseWidth = 4.0, rgba = black), samples)
            if (canvas != null) canvas.add(ink) else page!!.items.add(ink)
            val edit = ColorDropEdit(model, 0, Rect(0.0, 0.0, 240.0, 240.0), 1.0, 2.0)
            val decision = assertIs<DropAction.AddFill>(edit.decide(Pt(105.0, 105.0), blue))
            layers.select(originalLayer)
            assertFalse(edit.valid())
            assertNull(edit.command(decision, blue))
            layers.select(inkLayer.id)
            val command = assertNotNull(edit.command(decision, blue))
            command.redo()
            fun items() = canvas?.items ?: page!!.items
            assertSame(ink, items().last())
            assertEquals(inkLayer.id, items().first().layerId)
            command.undo()
            assertSame(ink, items().single())
            command.redo()
            val fill = assertIs<ShapeItem>(items().first())
            assertTrue(fill.isFill)
            assertEquals(blue, fill.fillRgba)
        }
    }
    @Test fun retainedStrokeBlocksChangingHeightAndCanvasRecoveryRemainsVisibleAfterColdStart() = exercise {
        open(file("Pages"))
        val first = window.focused
        window.openSide()
        val b = file("Drawing", LiteKind.CANVAS)
        open(b)
        val writer = first.editor!!
        window.tray.toggle(com.xnotes.core.tray.TrayItem.HIDE_TOOLBAR)
        writer.begin()
        window.toggleToolbar()
        assertFalse(window.tray.toolbarHidden)
        window.focused.editor!!.onToggleTabs!!.invoke()
        assertFalse(window.tabs.hidden)
        window.keep(first)
        assertTrue(window.split)
        writer.end(null, false)
        Snapshot.sendApplyNotifications()
        finish()
        assertFalse(window.split)
        window.openSide()
        open(b)
        val canvas = window.focused.editor!!
        canvas.dark = true
        assertEquals(black, canvas.canvasPaper())
        canvas.session.markEdited()
        window.close()
        window = workspace()
        window.restore()
        finish()
        assertFalse(window.hasDocument)
        assertEquals(b, library.pendingRecoveries().single().original)
    }

    @Test fun openTabsShowsFirstDocumentAddsRestAsSwitchableTabsAndPreservesExistingPairs() = exercise {
        val existingLeft = file("ExistingLeft")
        val existingRight = file("ExistingRight")
        val first = file("First")
        val second = file("Second", LiteKind.CANVAS)
        val third = file("Third")
        window.openPair(window.focused, existingLeft, existingRight)
        finish()
        val pairBefore = window.tabs.strip.pairs
        window.homeAll()
        finish()
        window.tabs.toggleHidden()
        assertTrue(window.tabs.hidden)

        window.openTabs(window.focused, listOf(first, second, third))
        finish()

        assertFalse(window.split)
        assertFalse(window.tabs.hidden)
        assertEquals(first, window.focused.path)
        assertEquals(listOf(existingLeft, existingRight, first, second, third), window.tabs.open.map { it.path })
        assertEquals(pairBefore, window.tabs.strip.pairs)

        // Switching to a background tab added by openTabs verifies its real documentId and opens cleanly.
        val secondId = assertNotNull(window.tabs.keyOf(second))
        window.changeTabs(window.tabs.strip.select(secondId))
        finish()
        assertEquals(second, window.focused.path)
        assertNotNull(window.focused.editor?.session?.canvas)

        val thirdId = assertNotNull(window.tabs.keyOf(third))
        window.changeTabs(window.tabs.strip.select(thirdId))
        finish()
        assertEquals(third, window.focused.path)
        assertNotNull(window.focused.editor?.session?.note)
    }

    @Test fun openTabsHandlesTwoFilesDisabledPreferenceAndMissingFirstFile() = exercise {
        val a = file("Alpha")
        val b = file("Beta")
        val missing = docs / "Missing.xnote"

        // If the first file fails to open, no background tabs are added.
        window.openTabs(window.focused, listOf(missing, b))
        finish()
        assertFalse(window.hasDocument)
        assertTrue(window.tabs.open.isEmpty())

        // Disabled preference refuses batch tab opening.
        prefs.updateTabs(false)
        window.openTabs(window.focused, listOf(a, b))
        finish()
        assertFalse(window.hasDocument)
        assertTrue(window.tabs.open.isEmpty())

        // Two files open cleanly as two separate tabs with the first active.
        prefs.updateTabs(true)
        window.openTabs(window.focused, listOf(a, b))
        finish()
        assertFalse(window.split)
        assertEquals(a, window.focused.path)
        assertEquals(listOf(a, b), window.tabs.open.map { it.path })
        assertTrue(window.tabs.strip.pairs.isEmpty())
    }

    @Test fun goHomeFromSplitExitsDirectlyToFullHomeAndPreservesPairForRestore() = exercise {
        val a = file("Left")
        val b = file("Right")
        window.openPair(window.focused, a, b)
        finish()
        assertTrue(window.split)
        window.panes.first().editor!!.panels.add()
        window.panes.last().editor!!.panels.add()

        window.goHome(window.focused)
        finish()

        assertFalse(window.split)
        assertFalse(window.hasDocument)
        assertEquals(1, window.panes.size)
        assertEquals(listOf(a, b), window.tabs.open.map { it.path })
        assertEquals(1, window.tabs.strip.pairs.size)
        for (path in listOf(a, b)) {
            assertIs<LiteOpen.Opened>(library.open(path)).session.use { assertEquals(2, it.note!!.pages.size) }
        }

        window.restoreTabs()
        finish()
        assertTrue(window.split)
        assertEquals(listOf(a, b), window.panes.map { it.path })
    }
}
