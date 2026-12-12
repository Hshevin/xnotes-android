package com.xnotes.iosapp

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

    private fun CoroutineScope.workspace() =
        WindowWorkspace("test", this, prefs, library, defaults, docs, leases) {}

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
}
