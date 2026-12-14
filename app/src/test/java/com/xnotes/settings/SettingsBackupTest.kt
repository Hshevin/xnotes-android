package com.xnotes.settings

import com.xnotes.core.model.Orientation
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.TapePattern
import com.xnotes.core.tools.EraseMode
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolbarItem
import com.xnotes.core.tools.ToolbarLayout
import com.xnotes.explorer.ExplorerLayout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupTest {

    private val mine = Settings(
        browseRoot = "content://tree/mine",
        toolbarColorCount = 3,
        recentDocs = listOf(RecentDoc("content://a", "a", 1L)),
        prefs = Preferences(fingerDraws = true, cacheMemoryMb = 512, tabCacheMb = 24, codeThemePath = "/data/mine.toml"),
    )

    @Test fun anExportLeavesThisDeviceBehind() {
        val out = SettingsBackup.portable(mine.toJson())
        assertFalse(out.has("browse_root"))
        assertFalse(out.has("recent_docs"))
        assertEquals(3, out.getInt("toolbar_color_count"))
        val prefs = out.getJSONObject("prefs")
        assertTrue(prefs.getBoolean("finger_draws"))
        assertFalse(prefs.has("cache_memory_mb"))
        assertFalse(prefs.has("tab_cache_mb"))
        assertFalse(prefs.has("code_theme_path"))
    }

    @Test fun anImportTakesWhatItCarriesAndKeepsTheRest() {
        val theirs = Settings(
            browseRoot = "content://tree/theirs",
            toolbarColorCount = 9,
            prefs = Preferences(fingerDraws = false, cacheMemoryMb = 96, pageColor = Rgba(1, 2, 3, 255)),
        )
        val incoming = SettingsBackup.portable(theirs.toJson())
        incoming.getJSONObject("prefs").put("tab_cache_mb", 8)
        incoming.remove("toolbar_layout")
        incoming.put("from_a_newer_version", true)
        val next = Settings.fromJson(SettingsBackup.merged(mine.toJson(), incoming))
        assertEquals(9, next.toolbarColorCount)
        assertFalse(next.prefs.fingerDraws)
        assertEquals(Rgba(1, 2, 3, 255), next.prefs.pageColor)
        assertEquals("content://tree/mine", next.browseRoot)
        assertEquals(1, next.recentDocs.size)
        assertEquals(512, next.prefs.cacheMemoryMb)
        assertEquals(24, next.prefs.tabCacheMb)
        assertEquals("/data/mine.toml", next.prefs.codeThemePath)
        assertEquals(mine.toolbarLayout, next.toolbarLayout)
    }

    @Test fun aBackupWithoutPreferencesKeepsThem() {
        val next = Settings.fromJson(SettingsBackup.merged(mine.toJson(), JSONObject().put("toolbar_color_count", 4)))
        assertEquals(4, next.toolbarColorCount)
        assertTrue(next.prefs.fingerDraws)
        assertNull(next.newNoteFlow)
    }

    /** This fixture is the actual export asserted by SettingsTransferTest on the simulator. */
    @Test fun ipadBackupKeepsItsMeaningAndAndroidFillsInMissingToolbarItems() {
        val source = checkNotNull(javaClass.getResourceAsStream("/ipad-settings.json")).bufferedReader().use { it.readText() }
        val root = JSONObject(source)
        assertEquals(SettingsBackup.FORMAT, root.getString("format"))
        assertEquals(SettingsBackup.VERSION, root.getInt("version"))
        val incoming = root.getJSONObject("settings")
        val next = Settings.fromJson(SettingsBackup.merged(mine.toJson(), incoming))
        assertEquals(mine.browseRoot, next.browseRoot)
        assertEquals(mine.recentDocs, next.recentDocs)
        assertEquals(mine.prefs.codeThemePath, next.prefs.codeThemePath)
        with(next.prefs) {
            assertEquals("dark", uiAppearance)
            assertEquals("toggle_previous", twoFingerTap)
            assertEquals("hide_tabs", incoming.getJSONObject("prefs").getString("three_finger_tap"))
            assertEquals("📖 YYYY", newNoteNameTemplate)
            assertEquals(PageSize.CUSTOM, defaultPageSize)
            assertEquals(Orientation.LANDSCAPE, defaultPageOrientation)
            assertEquals(150.25, customPageWidthMm, 0.0)
            assertTrue(minZoomEnabled && maxZoomEnabled)
            assertEquals(350, maxZoomPercent)
            assertEquals(ToolbarLook(ToolbarPosition.LEFT, ToolbarSize.COMPACT, true), toolbarLook)
            assertTrue(fingerDraws && perFolderViews && showExtensions)
            assertFalse(sidebarTrash || detectShapes || pdfHeadingBookmarks)
            assertEquals(48, autoScrollSpeed)
        }
        assertEquals(ExplorerLayout.LIST, next.explorerView.layout)
        assertEquals(9, next.toolbarColorCount)
        val entries = next.toolbarLayout.sections.flatMap { it.entries }
        assertEquals(ToolbarLayout.NOTE_ITEMS, entries.map { it.item }.toSet())
        assertFalse(entries.single { it.item == ToolbarItem.PEN }.visible)
        assertTrue(entries.single { it.item == ToolbarItem.SIDEBAR }.visible)
        assertEquals(ToolbarLayout.CANVAS_ITEMS, next.canvasToolbarLayout.sections.flatMap { it.entries }.map { it.item }.toSet())
        assertFalse(root.getBoolean("code_theme"))
        assertFalse(next.viewDefaultsDark.keepImages)
        assertFalse(next.viewDefaultsLight.keepImages)
        assertEquals(Rgba(1, 2, 3), next.viewDefaultsDark.multiply)
        assertEquals(next.viewDefaultsDark.mode, next.viewDefaultsLight.mode)
        assertEquals(Tool.TAPER, next.lastTool)
        assertEquals(11.0, next.configFor(Tool.TAPER).baseWidth, 0.0)
        assertTrue(next.configFor(Tool.PEN).stabilize)
        assertFalse(next.configFor(Tool.CALLIGRAPHY).pressureEnabled)
        assertEquals(0.75, next.configFor(Tool.CALLIGRAPHY).directionStrength, 0.0)
        assertEquals(Rgba(11, 22, 33), next.configFor(Tool.CALLIGRAPHY).colorOverride)
        assertEquals(0.44, next.configFor(Tool.HIGHLIGHTER).highlighterAlpha, 0.0)
        assertTrue(next.configFor(Tool.HIGHLIGHTER).highlighterInverse)
        assertEquals(EraseMode.AREA, next.configFor(Tool.ERASER).eraseMode)
        assertFalse(next.configFor(Tool.ERASER).scale)
        assertEquals(TapePattern.DOTS, next.configFor(Tool.TAPE).tapePattern)
        assertFalse(next.configFor(Tool.TAPE).scale)
        assertEquals(Rgba(5, 6, 7), next.configFor(Tool.TAPE).colorOverride)
        assertEquals(Rgba(1, 2, 3, 4), next.configFor(Tool.INSERT_SPACE).colorOverride)
        assertEquals(Rgba(42, 55, 93), next.shapeConfig.fillColor)
        assertEquals("IBM Plex Mono", next.textBox?.face?.id)
        assertEquals(Rgba(4, 5, 6, 7), next.textBox?.box?.fill)
        assertEquals(Rgba(4, 5, 6, 7), next.newTable.style.tint)
        assertFalse(next.toJson().has("ipad"))
    }
}
