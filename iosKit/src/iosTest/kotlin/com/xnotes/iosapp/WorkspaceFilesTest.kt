package com.xnotes.iosapp

import com.xnotes.iosapp.home.HomeState
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.ios.IosWorkspace
import com.xnotes.storage.lite.*
import com.xnotes.zotero.ZoteroLink
import okio.Path
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class WorkspaceFilesTest {
    private val fs = KFiles.system
    private val base = KFiles.tempDirectory() / Uuids.random()
    private val docs = (base / "Documents").also(fs::createDirectories)
    private val other = (base / "Cloud").also(fs::createDirectories)
    private val privateDir = base / "Private"
    private val suite = Uuids.random()
    private val defaults = NSUserDefaults(suiteName = suite)

    @AfterTest fun cleanup() {
        defaults.removePersistentDomainForName(suite)
        fs.deleteRecursively(base)
    }

    @Test fun sameRelativePathHasDistinctRecentPinTabSessionIndexAndZoteroLink() {
        fun files(root: Path) = WorkspaceFiles(IosWorkspace(root.name, root.name, root, root == docs), privateDir, docs)
        fun record(root: Path, page: Int): FileTab {
            val workspace = files(root)
            val folder = root / "Class"
            fs.createDirectory(folder)
            val home = HomeState(defaults, root = root)
            val tabs = DocumentTabs("s", defaults, root)
            val last = LastPresentationStore(defaults, root)
            assertTrue(home.recents.isEmpty() && home.pinnedFolders.isEmpty() && tabs.open.isEmpty())
            assertNull(last.load("s"))
            val result = workspace.store.create(folder, "Book", LiteKind.NOTE)
            val tab = assertIs<LiteOpen.Opened>(result).session.use { FileTab(it.path, it.documentId, page) }
            home.opened(tab.path, page.toLong())
            home.togglePinned(folder)
            tabs.shown(tab)
            last.save("s", tab.path, tab.page, tab.id)
            workspace.index.record(tab.path)
            workspace.links.put(ZoteroLink("u7", "P", "A", tab.id, null))
            assertTrue(workspace.library.setNotePinned(tab.path, true))
            return tab
        }
        val a = record(docs, 1)
        val legacy = fs.read(privateDir / "document-index.json") { readByteArray() }
        val b = record(other, 2)
        assertContentEquals(legacy, fs.read(privateDir / "document-index.json") { readByteArray() })
        fun verify(root: Path, tab: FileTab, absent: FileTab) {
            val workspace = files(root)
            val home = HomeState(defaults, root = root)
            assertEquals(tab.page.toLong(), home.recents.single().opened)
            assertEquals(tab.path, home.recents.single().path)
            assertEquals(tab.path.parent, home.pinnedFolders.single())
            assertEquals(tab, DocumentTabs("s", defaults, root).open.single())
            assertEquals(LastPresentationStore.Entry(tab.path, tab.page, tab.id), LastPresentationStore(defaults, root).load("s"))
            assertEquals(tab.path, workspace.index.pathFor(tab.id))
            assertNull(workspace.index.pathFor(absent.id))
            assertEquals(tab.id, workspace.links.find("u7", "A")?.documentId)
            assertEquals(listOf(tab.path), workspace.library.notePins())
        }
        verify(docs, a, b)
        verify(other, b, a)
    }

    @Test fun documentsContinuesReadingUnprefixedKeys() {
        val root = IosStorageLocations.documents
        val path = root / "${Uuids.random()}.xnote"
        fs.write(path, mustCreate = true) { writeUtf8("legacy") }
        try {
            defaults.setObject(listOf("12\t${path.name}"), "home.recents")
            defaults.setObject(listOf("Pinned"), "home.pinnedFolders")
            defaults.setObject(listOf("abc\t7\t${path.name}"), "scene.s.tabs")
            defaults.setObject("7\t${path.name}", "scene.s.lastPresentation")
            defaults.setObject("abc", "scene.s.lastPresentation.id")
            val home = HomeState(defaults, root = root)
            assertEquals(path, home.recents.single().path)
            assertEquals(root / "Pinned", home.pinnedFolders.single())
            assertEquals(FileTab(path, "abc", 7), DocumentTabs("s", defaults, root).open.single())
            assertEquals(LastPresentationStore.Entry(path, 7, "abc"), LastPresentationStore(defaults, root).load("s"))
        } finally { fs.delete(path) }
    }
}
