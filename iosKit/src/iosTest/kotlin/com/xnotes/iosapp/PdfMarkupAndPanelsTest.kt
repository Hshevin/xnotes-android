package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.AddMarkups
import com.xnotes.core.history.RemoveMarkup
import com.xnotes.core.history.ReplaceMarkup
import com.xnotes.core.model.*
import com.xnotes.core.pdf.TextQuad
import com.xnotes.core.room.RoomCut
import com.xnotes.core.tools.MarkupMode
import com.xnotes.core.tools.Tool
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.platform.ios.paperRect
import com.xnotes.storage.lite.LiteKind
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class PdfMarkupAndPanelsTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "pdf-panels-${Uuids.random()}"
    private val docs = (root / "Documents").also(fs::createDirectories)
    private val store = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
    private val suite = "xnotes-pdf-tools-${Uuids.random()}"
    private val defaults = NSUserDefaults(suiteName = suite)

    @AfterTest fun clean() {
        fs.deleteRecursively(root)
        NSUserDefaults.standardUserDefaults.removePersistentDomainForName(suite)
    }

    @Test fun bookmarksFollowPagesHistoryAndFileButReadOnlyCannotChangeThem() {
        val session = assertIs<LiteOpen.Opened>(store.create(docs, "Marks", LiteKind.NOTE)).session
        val path = session.path
        session.use {
            val editor = InkEditor(session, SaveWorker.Inline) {}
            val doc = session.note!!
            val page = doc.pages.first()
            editor.panels.toggleBookmark(page)
            editor.panels.updateBookmark(doc.bookmarks.single(), "Chapter")
            editor.panels.add()
            editor.panels.pages.move(listOf(page), doc.pages.size)
            assertEquals(1, doc.bookmarks.single().page)
            editor.panels.toggleBookmark(page)
            assertTrue(doc.bookmarks.isEmpty())
            editor.replay(true)
            assertEquals(Bookmark(1, "Chapter"), doc.bookmarks.single())
            editor.save(back = false)
        }
        assertIs<LiteOpen.Opened>(store.open(path)).session.use { reopened ->
            val reader = InkEditor(reopened, SaveWorker.Inline, readOnly = true) {}
            val doc = reopened.note!!
            reader.panels.toggleBookmark(doc.pages.last())
            reader.panels.updateBookmark(doc.bookmarks.single(), "Ignored")
            assertEquals(Bookmark(1, "Chapter"), doc.bookmarks.single())
            assertFalse(reopened.dirty)
        }
    }

    @Test fun tappingTheCornerRemovesAllMarksOnThatPageAsOneUndoableEdit() {
        val session = assertIs<LiteOpen.Opened>(store.create(docs, "Several", LiteKind.NOTE)).session
        session.use {
            val editor = InkEditor(it, SaveWorker.Inline) {}
            val note = it.note!!
            editor.panels.add()
            val marks = listOf(Bookmark(0, "One"), Bookmark(1, "Other"), Bookmark(0, "Two"))
            note.bookmarks.addAll(marks)
            editor.panels.toggleBookmark(note.pages.first())
            assertEquals(listOf(marks[1]), note.bookmarks.toList())
            editor.replay(true)
            assertEquals(marks, note.bookmarks.toList())
        }
    }

    @Test fun markupAndInsertSpaceSettingsPersistAcrossRelaunch() {
        val first = ToolSettings(defaults)
        assertEquals(MarkupMode.HIGHLIGHT, first.markupMode)
        assertTrue(first.eraseMarkups)
        assertNull(first.insertSpaceColor)

        first.setMarkupMode(MarkupMode.SQUIGGLY)
        first.setMarkupIntensity(0.45)
        first.setEraseMarkups(false)
        first.setInsertSpaceColor(Rgba(251, 248, 239))

        val second = ToolSettings(defaults)
        assertEquals(MarkupMode.SQUIGGLY, second.markupMode)
        assertEquals(0.45, second.markupIntensity, 1e-6)
        assertFalse(second.eraseMarkups)
        assertEquals(Rgba(251, 248, 239), second.insertSpaceColor)

        val markupCfg = second.config(Tool.MARKUP, dark = false)
        assertEquals(MarkupMode.SQUIGGLY, markupCfg.markupMode)
        assertEquals(0.45, markupCfg.markupIntensity, 1e-6)
        assertFalse(second.config(Tool.ERASER, dark = false).eraseMarkups)
    }

    @Test fun marginsAndPageRotationUndoRedoAndSurviveReopen() {
        assertIs<LiteOpen.Opened>(store.create(docs, "Margins", LiteKind.NOTE)).session.use { session ->
            val editor = InkEditor(session, SaveWorker.Inline) {}
            val doc = session.note!!
            val page = doc.pages.first()
            val origW = page.width
            val origH = page.height

            // Document-wide margins
            editor.panels.setMargins(allPages = true, PageMargins(left = 0.2, right = 0.1))
            assertEquals(PageMargins(left = 0.2, right = 0.1), doc.margins)
            assertEquals(origW * 1.3, page.paperRect(doc).w, 1e-3)

            // Current-page override
            editor.panels.setMargins(allPages = false, PageMargins(top = 0.25))
            assertEquals(0.25, page.resolvedMargins(doc).top)
            assertEquals(0.2, page.resolvedMargins(doc).left)

            // Quarter turn clockwise swaps width and height and rotates resolved margins
            editor.panels.pages.turn(listOf(page), 1)
            assertEquals(origH, page.width, 1e-3)
            assertEquals(origW, page.height, 1e-3)

            // Undo turn -> undo page margins -> undo doc margins
            editor.replay(undo = true)
            assertEquals(origW, page.width, 1e-3)
            assertEquals(origH, page.height, 1e-3)
            editor.replay(undo = true)
            assertTrue(page.margins.isEmpty)
            editor.replay(undo = true)
            assertTrue(doc.margins.isEmpty)

            // Redo all three and persist
            editor.replay(undo = false)
            editor.replay(undo = false)
            editor.replay(undo = false)
            editor.save()
            assertNull(editor.warning)
        }

        assertIs<LiteOpen.Opened>(store.open(docs / "Margins.xnote")).session.use { reopened ->
            val doc = reopened.note!!
            assertEquals(PageMargins(left = 0.2, right = 0.1), doc.margins)
            assertTrue(doc.pages.first().width > doc.pages.first().height)
        }
    }

    @Test fun markupsAndInsertSpaceRoundTripWithUndoRedo() {
        assertIs<LiteOpen.Opened>(store.create(docs, "Study", LiteKind.NOTE)).session.use { session ->
            val editor = InkEditor(session, SaveWorker.Inline) {}
            val doc = session.note!!
            val page = doc.pages.first()
            val startH = page.height

            val m1 = TextMarkup(
                id = TextMarkup.newId(),
                type = MarkupType.HIGHLIGHT,
                color = Rgba(255, 220, 0),
                intensity = 0.9,
                quads = listOf(TextQuad(20f, 30f, 140f, 44f, 0)),
                text = "Theorem 1",
                note = null,
                created = 1000L,
                modified = 1000L,
            )
            editor.recordText(AddMarkups(page, listOf(m1)).also { it.redo() })
            assertEquals(1, page.markups.size)

            val noted = m1.copy(type = MarkupType.UNDERLINE, note = "Check proof", modified = 2000L)
            editor.recordText(ReplaceMarkup(page, m1, noted).also { it.redo() })
            assertEquals("Check proof", page.markups.single().note)
            assertEquals(MarkupType.UNDERLINE, page.markups.single().type)

            // Open room via Insert Space
            val openCmd = checkNotNull(RoomCut.open(page, 100.0, 120.0, Rgba(251, 248, 239)))
            editor.recordText(openCmd)
            assertEquals(startH + 120.0, page.height, 1e-3)
            assertEquals(1, page.rooms.size)

            // Close half of the room
            val closeCmd = checkNotNull(RoomCut.close(page, page.rooms.single(), 140.0, 200.0))
            editor.recordText(closeCmd)
            assertEquals(startH + 60.0, page.height, 1e-3)

            // Undo close & open
            editor.replay(undo = true)
            assertEquals(startH + 120.0, page.height, 1e-3)
            editor.replay(undo = true)
            assertEquals(startH, page.height, 1e-3)
            assertTrue(page.rooms.isEmpty())

            // Redo open and save
            editor.replay(undo = false)
            assertEquals(1, page.rooms.size)
            editor.save()
            assertNull(editor.warning)
        }

        assertIs<LiteOpen.Opened>(store.open(docs / "Study.xnote")).session.use { reopened ->
            val page = reopened.note!!.pages.first()
            assertEquals(1, page.rooms.size)
            assertEquals(Rgba(251, 248, 239), page.rooms.single().color)
            assertEquals("Check proof", page.markups.single().note)
            assertEquals(MarkupType.UNDERLINE, page.markups.single().type)
        }
    }
}
