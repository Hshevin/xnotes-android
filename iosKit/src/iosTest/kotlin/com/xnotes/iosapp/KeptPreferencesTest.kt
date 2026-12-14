package com.xnotes.iosapp

import com.xnotes.core.model.Orientation
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.PageSizeChoice
import com.xnotes.core.tools.ToolbarItem
import com.xnotes.core.tools.ToolbarLayout
import com.xnotes.settings.ToolbarLook
import com.xnotes.settings.ToolbarPosition
import com.xnotes.settings.ToolbarSize
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeptPreferencesTest {
    private val suite = "kept-" + NSUUID().UUIDString
    private val defaults = NSUserDefaults(suiteName = suite)
    private fun load() = IosPreferencesState(defaults)

    @Test
    fun everyNewSettingOutlivesALaunchAndResets() = try {
        val first = load()
        val hidden = first.noteToolbar.toggleVisible(0, 0).addSection()
        with(first) {
            appearance = "dark"; splitPosition = "top"; zoomLockPan = "double"; noteNameTemplate = "note_YYYY"
            newPage = PageSizeChoice(PageSize.CUSTOM, Orientation.LANDSCAPE, 120.5, 88.0)
            hidePageBorders = true; pdfHeadingBookmarks = false; homeOpensTo = "shelves"; tapPreviews = true; showFolderCounts = false
            toolbarLook = ToolbarLook(ToolbarPosition.LEFT, ToolbarSize.COMPACT, floating = true)
            toolbarColors = 8; noteToolbar = hidden
        }
        with(load()) {
            assertEquals(listOf("dark", "top", "double", "note_YYYY", "shelves"), listOf(appearance, splitPosition, zoomLockPan, noteNameTemplate, homeOpensTo))
            assertEquals(PageSizeChoice(PageSize.CUSTOM, Orientation.LANDSCAPE, 120.5, 88.0), newPage)
            assertEquals(listOf(true, false, true, false), listOf(hidePageBorders, pdfHeadingBookmarks, tapPreviews, showFolderCounts))
            assertEquals(ToolbarLook(ToolbarPosition.LEFT, ToolbarSize.COMPACT, floating = true), toolbarLook)
            assertEquals(8, toolbarColors)
            assertEquals(hidden, noteToolbar)
            reset()
        }
        with(load()) {
            assertEquals("system", appearance)
            assertEquals(PageSizeChoice(PageSize.A4), newPage)
            assertEquals(ToolbarLook(), toolbarLook)
            assertTrue(noteToolbar.sections.all { s -> s.entries.all { it.visible } })
        }
    } finally {
        defaults.removePersistentDomainForName(suite)
    }

    @Test
    fun oldCanvasOrderMigratesWithoutChangingCustomBars() = try {
        val old = listOf(
            listOf("+pen", "+highlighter", "+eraser"),
            listOf("+pan", "+select", "+lasso"),
            listOf("+wand", "+tape", "+shape", "+map", "+text", "+ruler", "+screenshot", "+ai"),
            listOf("+image"), listOf("+colors"), listOf("+undo", "+redo"),
        )
        defaults.setObject(old, "toolbar.canvas")
        assertEquals(IosPreferencesState.CANVAS_BAR_DEFAULT, load().canvasToolbar)
        defaults.setObject(old.reversed(), "toolbar.canvas")
        assertEquals(ToolbarItem.UNDO, load().canvasToolbar.sections.first().entries.first().item)
    } finally {
        defaults.removePersistentDomainForName(suite)
    }

    @Test
    fun barsHoldOnlyWhatThisAppDraws() {
        val prefs = load()
        assertTrue(ToolbarItem.SEARCH !in IosPreferencesState.NOTE_BAR)
        assertEquals(IosPreferencesState.NOTE_BAR, prefs.noteToolbar.sections.flatMap { it.entries }.map { it.item }.toSet())
        assertEquals(IosPreferencesState.CANVAS_BAR, prefs.canvasToolbar.sections.flatMap { it.entries }.map { it.item }.toSet())
        assertTrue(ToolbarItem.MAP !in IosPreferencesState.NOTE_BAR && ToolbarItem.MARKUP !in IosPreferencesState.CANVAS_BAR)
        assertTrue(ToolbarLayout.DEFAULT.sections.size >= prefs.noteToolbar.sections.size)
    }
}
