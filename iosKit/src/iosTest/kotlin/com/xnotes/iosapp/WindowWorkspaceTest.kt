package com.xnotes.iosapp

import androidx.compose.runtime.snapshots.Snapshot
import com.xnotes.core.tools.Tool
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
        prefs.updateTabs(true)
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
        WindowWorkspace(name, this, prefs, library, defaults, docs, leases, worker, { movedTo }) {}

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
        window.changeTabs(window.tabs.strip.select(original))
        finish()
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
}
