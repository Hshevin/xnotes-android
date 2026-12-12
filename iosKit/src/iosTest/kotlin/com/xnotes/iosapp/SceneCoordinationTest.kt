package com.xnotes.iosapp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.xnotes.iosapp.home.HomeDragState
import com.xnotes.kio.FileIdentity
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import okio.Path.Companion.toPath
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class SceneCoordinationTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "scene-coord-${Uuids.random()}"
    private val suite = "scene-coord-${Uuids.random()}"
    private val defaults = NSUserDefaults(suiteName = suite)

    @BeforeTest fun setUp() { fs.createDirectories(root) }

    @AfterTest fun tearDown() {
        defaults.removePersistentDomainForName(suite)
        fs.deleteRecursively(root)
    }

    @Test fun openInTabsDefaultsOnAndRespectsAnExplicitChoiceUntilReset() {
        val prefs = IosPreferencesState(defaults)
        assertTrue(prefs.tabsEnabled)
        prefs.updateTabs(false)
        val reloaded = IosPreferencesState(defaults)
        assertFalse(reloaded.tabsEnabled)
        reloaded.reset()
        assertTrue(reloaded.tabsEnabled)
        assertTrue(IosPreferencesState(defaults).tabsEnabled)
    }

    @Test fun tabsTrackPageAndMovesAcrossRelaunchWithoutOwningSessions() {
        val tabs = DocumentTabs("one", defaults, root)
        val a = FileTab(root / "Week 1" / "A.xnote", "a")
        val b = FileTab(root / "B.xcanvas", "b")
        val c = FileTab(root / "C.xnote", "c")
        tabs.shown(a)
        tabs.shown(b)
        tabs.shown(c)
        tabs.shown(b)
        assertEquals(listOf(a, b, c), tabs.open)
        assertEquals(c, tabs.neighbour(b.path))
        tabs.rememberPage(a.path, 8)
        tabs.followMove(root / "Week 1", root / "Study")
        val moved = FileTab(root / "Study" / "A.xnote", "a", 8)
        tabs.close(b.path)
        assertEquals(b, tabs.closed.single())
        tabs.shown(b)
        assertTrue(tabs.closed.isEmpty())
        tabs.followMove(c.path, null)
        assertEquals(listOf(moved, b), DocumentTabs("one", defaults, root).open)
        assertTrue(DocumentTabs("two", defaults, root).open.isEmpty())
        assertEquals(moved, tabs.neighbour(b.path))
        tabs.close(b.path)
        assertNull(tabs.neighbour(moved.path))
        tabs.keepVisible()
        assertEquals(listOf(moved), DocumentTabs("one", defaults, root).open)
        assertTrue(tabs.closed.isEmpty())
        tabs.sync(emptyList(), null)
        tabs.keepVisible()
        assertTrue(DocumentTabs("one", defaults, root).open.isEmpty())
    }

    @Test fun reopeningABatchStartsWithTheVisibleTabThenUnwindsHiddenTabs() {
        val tabs = DocumentTabs("batch", defaults, root)
        val files = (1..14).map { FileTab(root / "File $it.xnote", "id$it") }
        files.forEach(tabs::shown)
        tabs.shown(files[1])
        tabs.apply(tabs.strip.close(tabs.strip.rightOf(tabs.keyOf(files[0].path)!!)))
        assertEquals(listOf(files.first()), tabs.open)
        assertEquals(listOf(files[1]) + files.takeLast(9).asReversed(), tabs.closed)
    }

    @Test fun twoPanesEditDifferentFilesWhileSameFileFallsBackToReadOnly() {
        val ids = mapOf(
            "/docs/A.xnote".toPath() to FileIdentity(1L, 101L),
            "/docs/alias/A.xnote".toPath() to FileIdentity(1L, 101L),
            "/docs/B.xnote".toPath() to FileIdentity(1L, 202L),
        )
        val leases = DocumentLeases { ids[it] }

        val firstA = leases.acquire("scene-1", "/docs/A.xnote".toPath())
        val firstB = leases.acquire("scene-2", "/docs/B.xnote".toPath())
        assertTrue(firstA.writable)
        assertTrue(firstB.writable)

        val secondSameFile = leases.acquire("scene-2", "/docs/alias/A.xnote".toPath())
        assertFalse(secondSameFile.writable)
        assertTrue(leases.isEditedElsewhere("scene-2", "/docs/A.xnote".toPath()))
        assertFalse(leases.isEditedElsewhere("scene-1", "/docs/A.xnote".toPath()))

        secondSameFile.close()
        assertTrue(leases.isEditedElsewhere("scene-2", "/docs/A.xnote".toPath()))

        val revBefore = leases.revision
        firstA.close()
        assertTrue(leases.revision > revBefore)

        val promoted = leases.acquire("scene-2", "/docs/A.xnote".toPath())
        assertTrue(promoted.writable)
        promoted.close()
        firstB.close()
    }

    @Test fun lastPresentationReopensCleanExistingNoteAndSkipsMissingOrRecoveringOnes() {
        val store = LastPresentationStore(defaults, root, fs)
        val note = root / "Study" / "Week1.xnote"
        fs.createDirectories(note.parent!!)
        fs.write(note) { writeUtf8("stub") }

        store.save("scene-1", note, pageIndex = 4)
        val loaded = assertNotNull(store.load("scene-1"))
        assertEquals(note, loaded.path)
        assertEquals(4, loaded.pageIndex)

        assertNull(store.load("scene-1", pendingRecoveryPaths = setOf(note)))

        store.save("scene-1", note, pageIndex = 2)
        fs.delete(note)
        assertNull(store.load("scene-1"))
    }

    @Test fun dragStateRejectsSelfParentAndSubtreeTargets() {
        val drag = HomeDragState()
        val courses = "/docs/Courses".toPath()
        val math = courses / "Math"
        val archive = "/docs/Archive".toPath()
        val note = courses / "Lecture.xnote"

        drag.registerFolder(courses, Rect(0f, 0f, 100f, 50f))
        drag.registerFolder(math, Rect(0f, 60f, 100f, 110f))
        drag.registerFolder(archive, Rect(0f, 120f, 100f, 170f))

        // Dragging a note onto its current parent folder should not drop; onto a sibling subfolder should.
        drag.start(listOf(note), Offset(20f, 20f))
        assertNull(drag.hoveredFolder)
        drag.move(Offset(0f, 60f))
        assertEquals(math, drag.hoveredFolder)
        assertEquals(listOf(note) to math, drag.finish())

        // Dragging a folder onto its own child folder must be rejected; onto Archive is allowed.
        drag.start(listOf(courses), Offset(20f, 80f))
        assertNull(drag.hoveredFolder)
        drag.move(Offset(0f, 60f))
        assertEquals(archive, drag.hoveredFolder)
    }

    @Test fun importBundleCreatesIndependentDocumentUuidWithoutCollidingNames() {
        val docs = root / "Docs"
        val priv = root / "Private"
        val incoming = root / "Incoming"
        fs.createDirectories(docs)
        fs.createDirectories(incoming)
        val testStore = com.xnotes.storage.lite.LiteStore(
            fs, docs, priv, com.xnotes.platform.ios.CgImageCodec, com.xnotes.platform.ios.CgTextMeasurer,
        )
        val created = assertIs<com.xnotes.storage.lite.LiteOpen.Opened>(
            testStore.create(docs, "SharedNote", com.xnotes.storage.lite.LiteKind.NOTE),
        )
        val originalId = created.session.documentId
        val originalPath = created.session.path
        created.session.close()

        val externalCopy = incoming / "SharedNote.xnote"
        fs.copy(originalPath, externalCopy)

        val importedPath = assertNotNull(testStore.importBundle(docs, externalCopy))
        assertEquals("SharedNote (2).xnote", importedPath.name)
        assertIs<com.xnotes.storage.lite.LiteOpen.Opened>(testStore.open(importedPath)).session.use { reopened ->
            assertNotEquals(originalId, reopened.documentId)
        }
    }
}
