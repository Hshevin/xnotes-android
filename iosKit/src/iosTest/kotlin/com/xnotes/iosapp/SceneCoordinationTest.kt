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

    @Test fun twoWindowsEditDifferentFilesWhileSameFileFallsBackToReadOnly() {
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
