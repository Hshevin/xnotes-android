package com.xnotes.iosapp

import com.xnotes.core.infinite.CanvasBackground
import com.xnotes.core.model.*
import com.xnotes.core.pal.FontFace
import com.xnotes.core.shapes.Head
import com.xnotes.core.text.TableBorders
import com.xnotes.core.text.TableDefaults
import com.xnotes.core.text.TableStyle
import com.xnotes.core.tools.*
import com.xnotes.explorer.*
import com.xnotes.format.SettingsArchive
import com.xnotes.iosapp.home.HomeState
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.settings.ToolbarLook
import com.xnotes.settings.ToolbarPosition
import com.xnotes.settings.ToolbarSize
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class SettingsTransferTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val zip = root / "backup.zip"
    private val suite = Uuids.random()
    private val defaults = NSUserDefaults(suiteName = suite)
    private val fonts = UserFontStore(root / "fonts")
    private val themes = CodeThemeStore(defaults, root / "code.toml")
    private val transfer = SettingsTransfer(defaults, fonts, themes)
    private val prefs = IosPreferencesState(defaults)
    private val tools = ToolSettings(defaults)
    private val views = NoteViews(defaults)
    private val home = HomeState(defaults, prefs, root)

    @BeforeTest fun setup() = fs.createDirectories(root)
    @AfterTest fun cleanup() {
        defaults.removePersistentDomainForName(suite)
        fs.deleteRecursively(root)
    }

    private fun read(settings: String): SettingsTransfer.Backup {
        val header = """{"format":"xnotes-settings","version":1,"settings":$settings}"""
        SettingsArchive.write(zip, header.encodeToByteArray(), emptyList())
        return assertNotNull(transfer.read(zip))
    }

    private fun configure() {
        with(prefs) {
            codeHighlighting = false
            appearance = "dark"; splitPosition = "top"; zoomLockPan = "double"
            updateTap(2, FingerAction.PREVIOUS); updateTap(3, FingerAction.TABS); updateTap(4, FingerAction.REDO)
            updateDoubleTap("lasso"); updateSqueeze("undo")
            updateKeepAwake(true); updateMomentum(false); updateMinimap(false); updateTabs(false)
            noteNameTemplate = "📖 YYYY"; newPage = PageSizeChoice(PageSize.CUSTOM, Orientation.LANDSCAPE, 150.25, 92.0)
            corners = com.xnotes.settings.CornerStyle.SOFT
            newNoteStyle = PageStyle(Rgba(250, 249, 240), "dots", Rgba(1, 2, 3, 90), 31.5)
            newCanvas = CanvasBackground(PagePattern.LINES, Rgba(7, 8, 9, 80), 44.0, Rgba(251, 250, 240))
            hidePageBorders = true; updatePreferBodyPageNumbers(false)
            updateZoomLimits(60, 350, true)
            homeOpensTo = "last"; tapPreviews = true; showFolderCounts = false
            updateShowExtensions(true); updateSidebarRecent(false); updateSidebarPinned(false)
            updateSidebarColours(false); updateSidebarTrash(false); updateTrashDays(7); updateDateStyle("date")
            updateSwitcherLayouts(listOf(ExplorerLayout.GRID, ExplorerLayout.LIST))
            pdfHeadingBookmarks = false; updateAutoScrollSpeed(48); updateFingerDrawing(true)
            toolbarLook = ToolbarLook(ToolbarPosition.LEFT, ToolbarSize.COMPACT, true)
            toolbarColors = 9
            noteToolbar = noteToolbar.toggleVisible(0, 0).addSection()
            canvasToolbar = canvasToolbar.moveSection(0, 1)
        }
        home.setView(ExplorerView(ExplorerLayout.LIST, TileSize.XL, ThumbShape.PAGE, false, false, false, true, false,
            GroupBy.COLOUR, ExplorerSortKey.SIZE, false, FolderPlacement.MIXED, true, false))
        prefs.updatePerFolderViews(true)
        views.defaults = NoteView(ViewingMode.COVER, true, 99, 7, 98, 10, Rgba(1, 2, 3), Rgba(4, 5, 6), keepImages = false,
            verticalScroll = false, freeMovement = true, rotation = 90)
        with(tools) {
            pickColor(3); setCustomColor(Rgba(31, 32, 33))
            setPenStyle(Tool.TAPER); setNeon(true); setOpacityEnabled(true); setOpacity(0.75)
            setStabilize(true); setShapeSnap(false); setHighlighterStraight(true); setHighlighterAlpha(0.44)
            updateStroke(Tool.PEN) { copy(stabilize = true, pressureMinFactor = 0.5, neon = true, neonStrength = 0.7) }
            updateStroke(Tool.DASHED) { copy(dashLength = 14.0, dashGap = 6.0, scale = false) }
            updateStroke(Tool.CALLIGRAPHY) { copy(pressureEnabled = false, directionStrength = 0.75, colorOverride = Rgba(11, 22, 33)) }
            updateStroke(Tool.SPEED) { copy(speedStrength = 0.5, speedSmoothing = 0.75, speedTop = 0.9) }
            updateStroke(Tool.TAPER) { copy(taperMinFactor = 0.25, stabilizeTrail = 10.0, stabilizeCrossover = 120.0) }
            updateStroke(Tool.HIGHLIGHTER) { copy(highlighterInverse = true, scale = false, stabilize = true) }
            setArea(true); setEraserScale(false); setEraserAutoReturn(true); setSelectAutoReturn(true); setScribbleErase(false); setEraseMarkups(false)
            for ((index, pen) in PEN_STYLES.withIndex()) setWidth(pen, 7.0 + index)
            setWidth(Tool.HIGHLIGHTER, 22.0); setWidth(Tool.ERASER, 12.0); setWidth(Tool.TAPE, 50.0)
            setMarkupMode(MarkupMode.UNDERLINE); setMarkupIntensity(0.6)
            setTapeMode(TapeMode.FREEHAND); setTapePattern(TapePattern.DOTS); setTapeScale(false); setTapeColorOverride(Rgba(5, 6, 7))
            setInsertSpaceColor(Rgba(1, 2, 3, 4))
            setShape(ShapeConfig(preset = "rectangle", strokeWidth = 7.0, fill = true, fillColor = Rgba(42, 55, 93),
                fillAlpha = 0.34, neon = true, neonStrength = 0.8, dashed = true, dashLength = 9.0, dashGap = 11.0,
                perfect = true, fromCentre = true, headEnd = Head.OPEN, shapePage = 2, connectorPage = 1))
            setBoxDefaults(BoxDefaults(FontFace("IBM Plex Mono"), 19.25, Rgba(1, 2, 3), BoxStyle(Rgba(4, 5, 6, 7), Rgba(8, 9, 10), 1.25, 11.0)))
            setTableDefaults(TableDefaults(5, 4, TableStyle(3.0, Rgba(44, 45, 46), 1.5, TableBorders.HORIZONTAL, true, true, Rgba(4, 5, 6, 7))))
        }
    }

    private fun json() = SettingsArchive.read(zip) { _, _ -> fail("Unexpected font") }

    @Test fun helixFileSurvivesRelaunchAndBackupWhileBadImportsLeaveTheThemeUntouched() {
        val name = "自定义.toml"
        val bytes = """
            keyword = "#112233"
            function = "#445566"
            string = "#778899"
            comment = "#abcdef"
            "ui.background" = { bg = "#102030" }
        """.trimIndent().encodeToByteArray()
        assertTrue(prefs.codeHighlighting)
        assertTrue(themes.importTheme(bytes, name))
        val loaded = assertNotNull(CodeThemeStore(defaults, root / "code.toml").current)
        assertEquals(name, loaded.name)
        assertEquals(Rgba(17, 34, 51), loaded.theme.colorFor("keyword.return"))
        assertEquals(Rgba(16, 32, 48), loaded.theme.background)
        assertFalse(themes.importTheme("bogus".encodeToByteArray(), "broken.toml"))
        assertFalse(themes.importTheme(bytes + 0xff.toByte(), null))
        assertEquals(name, themes.current?.name)
        assertContentEquals(bytes, fs.read(root / "code.toml") { readByteArray() })
        transfer.export(zip)
        var extracted: ByteArray? = null
        val header = SettingsArchive.read(zip, theme = { extracted = it }) { _, _ -> fail("Unexpected font") }
        assertContentEquals(bytes, extracted)
        assertContains(header, "\"code_theme\":true")
        assertContains(header, "\"code_theme_name\":\"自定义.toml\"")
        assertFalse("code_theme_path" in header)
        val saved = assertNotNull(transfer.read(zip))
        themes.reset()
        assertNull(themes.current)
        transfer.export(zip)
        val builtin = assertNotNull(transfer.read(zip))
        transfer.apply(saved)
        assertEquals(name, themes.current?.name)
        assertContentEquals(bytes, fs.read(root / "code.toml") { readByteArray() })
        transfer.apply(read("{}")) // Older backups did not carry a theme choice.
        assertEquals(name, themes.current?.name)
        SettingsArchive.write(zip, header.encodeToByteArray(), emptyList(), "bad theme".encodeToByteArray())
        assertNull(transfer.read(zip))
        assertEquals(name, themes.current?.name)
        transfer.apply(builtin)
        assertNull(themes.current)
        assertFalse(fs.exists(root / "code.toml"))
        assertNull(defaults.stringForKey("code_theme_name"))
    }

    @Test fun exportRoundTripsIncludingBothBarsViewsAndTools() {
        configure()
        transfer.export(zip)
        val original = json()
        assertEquals(importFixture("ipad-settings.json").decodeToString().trimEnd(), original)
        val backup = assertNotNull(transfer.read(zip))
        val view = home.defaultView
        val reading = views.defaults
        val other = Uuids.random()
        val dest = NSUserDefaults(suiteName = other)
        try {
            val next = SettingsTransfer(dest, fonts, CodeThemeStore(dest, root / "other.toml"))
            val open = IosPreferencesState(dest)
            val state = HomeState(dest, open, root)
            val ink = ToolSettings(dest)
            assertEquals(ExplorerView(), state.defaultView)
            next.apply(backup)
            open.reload()
            ink.reload()
            assertFalse(open.codeHighlighting)
            assertEquals(1, open.viewRevision)
            assertEquals(view, state.defaultView)
            assertEquals(reading, NoteViews(dest).defaults)
            assertEquals(prefs.newPage, open.newPage)
            assertEquals(prefs.corners, open.corners)
            assertEquals(prefs.newNoteStyle, open.newNoteStyle)
            assertEquals(prefs.newCanvas, open.newCanvas)
            assertEquals(prefs.noteToolbar, open.noteToolbar)
            assertEquals(prefs.canvasToolbar, open.canvasToolbar)
            assertEquals((2..4).map(prefs::tap), (2..4).map(open::tap))
            assertEquals(prefs.squeezeAction, open.squeezeAction)
            assertEquals(prefs.doubleTapAction, open.doubleTapAction)
            assertEquals(tools.shapeConfig, ink.shapeConfig)
            assertEquals(tools.boxDefaults, ink.boxDefaults)
            assertEquals(tools.tableDefaults, ink.tableDefaults)
            assertEquals(tools.penStyle, ink.penStyle)
            for (tool in ToolDefaults.persistedTools) assertEquals(tools.config(tool, false), ink.config(tool, false))
            next.export(zip)
            assertEquals(original, json())
        } finally { dest.removePersistentDomainForName(other) }
    }

    @Test fun everyKeyIsTransferredOrLocalAndNoSecretsTravel() {
        configure()
        val local = setOf("home.rail", "home.pinnedFolders", "home.recents", "home.folderViews", "note.view.document",
            "scene.a.tabs", "scene.a.tabs.hidden", "scene.a.tabs.pairs", "scene.a.stacked", "scene.a.ratio", "scene.a.tray",
            "scene.a.lastPresentation", "scene.a.lastPresentation.id", "zotero.selected", "zotero.expanded", "zotero.treeHidden",
            "ai.apiKey", "ai.token", "zotero.apiKey", "webdav.password")
        for (key in local) defaults.setObject("PRIVATE_TEST_VALUE", key)
        transfer.export(zip)
        val encoded = json()
        for (key in local) assertFalse(key in encoded, key)
        assertFalse("PRIVATE_TEST_VALUE" in encoded)
        assertFalse(Regex("api[_-]?key|secret|password|token|credential|zotero|webdav", RegexOption.IGNORE_CASE).containsMatchIn(encoded))
        val backup = assertNotNull(transfer.read(zip))
        defaults.removePersistentDomainForName(suite)
        transfer.apply(backup)
        val portable = prefs.keys + tools.keys + setOf("home.layout", "home.sortKey", "home.descending", "home.groupBy", "home.viewBlob", "note.viewDefaults")
        val written = defaults.persistentDomainForName(suite).orEmpty().keys.filterIsInstance<String>().toSet()
        assertTrue(portable.intersect(local).isEmpty())
        assertEquals(portable, written, "Classify new defaults in SettingsTransfer or SettingsTransferTest.local. Missing: ${portable - written}, extra: ${written - portable}")
    }

    @Test fun readsAndroidSettingsStructureWithoutApplyingOrRevertingNewerEdits() {
        prefs.updateTap(3, FingerAction.ERASER)
        prefs.updateKeepAwake(true)
        tools.setCustomColor(Rgba(1, 2, 3))
        val backup = read("""{
            "prefs":{"ui_appearance":"light","new_split_position":"left","zoom_lock_pan":"none",
                "two_finger_tap":"toggle_pan","three_finger_tap":"toggle_lasso","finger_draws":true,
                "default_page_size":"Letter","default_page_orientation":"landscape","show_body_page_numbers":false,
                "min_zoom_enabled":false,"min_zoom_percent":50,"max_zoom_enabled":true,"max_zoom_percent":450,
                "switcher_layouts":["gallery","columns"],"autoscroll_speed":15,"toolbar_position":"bottom"},
            "active_color":1,"last_tool":"speed","toolbar_color_count":7,
            "tools":{"pen":{"base_width":9,"neon":false},"speed":{"base_width":5,"neon":true,"opacity":0.35},
                "eraser":{"erase_mode":"area","erase_markups":false},"highlighter":{"highlighter_alpha":0.65},
                "shape":{"stroke_width":4,"preset":"rectangle","fill_color":[23,24,25,26]},
                "insert_space":{"color_override":[3,7,9,255]},"markup":{"markup_mode":"strikeout"},
                "tape":{"base_width":60,"tape_mode":"rectangle","tape_pattern":"grid"}},
            "text_box":{"face":"serif","size_pt":22,"border_width":2.25},"new_table":{"rows":6,"header_row":true},
            "toolbar_layout":{"sections":[[{"id":"home","visible":true},{"id":"eraser","visible":false}]]},
            "canvas_toolbar_layout":{"sections":[[{"id":"map","visible":true}]]},
            "explorer_view":{"layout":"columns","sort_key":"name","show_kind":false},
            "view_defaults_light":{"mode":"double","invert":20,"screen":"#010203"},"view_defaults_dark":{"invert":80},
            "recent_docs":[{"uri":"bad"}],"pinned_folders":[{"uri":"bad"}],"folder_views":{"bad":{}}
        }""")
        assertEquals("system", IosPreferencesState(defaults).appearance)
        assertEquals(FingerAction.ERASER, IosPreferencesState(defaults).tap(3))
        prefs.toolbarLook = ToolbarLook(size = ToolbarSize.COMFORTABLE)
        tools.setTableDefaults(TableDefaults(cols = 9))
        prefs.updateZoomLimits(55, null, true)
        transfer.apply(backup)
        prefs.reload(); tools.reload()
        with(prefs) {
            assertEquals("light", appearance); assertEquals("left", splitPosition); assertEquals("none", zoomLockPan)
            assertEquals(FingerAction.PAN, tap(2)); assertEquals(FingerAction.LASSO, tap(3))
            assertTrue(fingerDrawing && keepAwake); assertFalse(preferBodyPageNumbers)
            assertEquals(PageSize.LETTER, newPage.size); assertEquals(Orientation.LANDSCAPE, newPage.orientation)
            assertNull(minZoom); assertEquals(450, maxZoom); assertEquals(15, autoScrollSpeed)
            assertEquals(listOf(ExplorerLayout.GALLERY, ExplorerLayout.COLUMNS), switcherLayouts)
            assertEquals(ToolbarLook(ToolbarPosition.BOTTOM, ToolbarSize.COMFORTABLE), toolbarLook)
            assertEquals(7, toolbarColors)
            val first = noteToolbar.sections.first().entries.first()
            assertEquals(ToolbarItem.ERASER, first.item); assertFalse(first.visible)
            assertEquals(ToolbarItem.MAP, canvasToolbar.sections.first().entries.first().item)
            assertEquals(IosPreferencesState.NOTE_BAR, noteToolbar.sections.flatMap { it.entries }.map { it.item }.toSet())
        }
        with(tools) {
            assertEquals(1, colorIndex); assertNull(customColor)
            assertEquals(Tool.SPEED, penStyle); assertEquals(9.0, width(Tool.PEN)); assertEquals(5.0, width(Tool.SPEED))
            assertTrue(neon && area); assertFalse(eraseMarkups); assertEquals(0.35, opacity)
            assertFalse(strokeConfig(Tool.PEN).neon)
            assertEquals(0.65, highlighterAlpha); assertEquals(MarkupMode.STRIKEOUT, markupMode)
            assertEquals(Rgba(23, 24, 25, 26), shapeConfig.fillColor); assertEquals(Rgba(3, 7, 9), insertSpaceColor)
            assertEquals(TapePattern.GRID, tapePattern); assertEquals(TapeMode.RECTANGLE, tapeMode)
            assertEquals(22.0, boxDefaults.sizePt); assertEquals(2.25, boxDefaults.box.borderWidth)
            assertEquals(6, tableDefaults.rows); assertEquals(9, tableDefaults.cols); assertTrue(tableDefaults.style.headerRow)
        }
        assertEquals(ExplorerLayout.COLUMNS, home.defaultView.layout); assertFalse(home.defaultView.showKind)
        assertEquals(NoteView(mode = ViewingMode.DOUBLE, invert = 20, screen = Rgba(1, 2, 3)), views.defaults)
        for (name in listOf("home.pinnedFolders", "home.recents", "home.folderViews")) assertNull(defaults.objectForKey(name))
    }

    @Test fun androidOmitsTheFactoryKeepImagesValueButOldIpadBackupsLeaveItAlone() {
        views.defaults = NoteView(keepImages = false)
        transfer.apply(read("""{"ipad":{},"view_defaults_light":{},"view_defaults_dark":{}}"""))
        assertFalse(views.defaults.keepImages)
        transfer.apply(read("""{"view_defaults_light":{},"view_defaults_dark":{"keepImages":false}}"""))
        assertTrue(views.defaults.keepImages)
        transfer.apply(read("""{"prefs":{"ui_appearance":"dark"},"view_defaults_light":{},"view_defaults_dark":{"keepImages":false}}"""))
        assertFalse(views.defaults.keepImages)
    }

    @Test fun badFieldsAreSkippedIndividuallyIncludingNestedObjects() {
        configure()
        val before = prefs.newPage
        val shape = tools.shapeConfig
        val table = tools.tableDefaults
        transfer.apply(read("""{"prefs":{"autoscroll_speed":101,"ui_appearance":true,"show_extensions":"false",
            "min_zoom_enabled":true,"min_zoom_percent":9999,"max_zoom_percent":21,"default_page_size":"invalid",
            "custom_page_width_mm":-1,"new_split_position":"bottom","trash_days":5.2},
            "tools":{"pen":{"base_width":"4","opacity":-0.2},"shape":{"stroke_width":1e4,"fill_color":[1,2,555,4],"fill":false}},
            "toolbar_color_count":0,"active_color":-1,"toolbar_layout":{"sections":[[{"id":"pen","visible":1}]]},
            "new_table":{"rows":0,"cols":1.5,"padding_pt":-5,"line_color":[true,2,3]},
            "ipad":{"pencil_squeeze":"unknown","minimap":true}}"""))
        prefs.reload(); tools.reload()
        assertEquals(before, prefs.newPage)
        assertEquals(48, prefs.autoScrollSpeed); assertEquals("dark", prefs.appearance)
        assertTrue(prefs.showExtensions); assertTrue(prefs.minimap); assertEquals("bottom", prefs.splitPosition)
        assertEquals(60, prefs.minZoom); assertEquals(350, prefs.maxZoom); assertEquals(7, prefs.trashDays)
        assertEquals("undo", prefs.squeezeAction); assertEquals(9, prefs.toolbarColors)
        assertEquals(7.0, tools.width(Tool.PEN)); assertEquals(0.75, tools.opacity)
        assertEquals(0.75, tools.strokeConfig(Tool.CALLIGRAPHY).directionStrength)
        assertEquals(shape.copy(fill = false), tools.shapeConfig); assertEquals(table, tools.tableDefaults)
        assertEquals(3, tools.colorIndex)
    }

    @Test fun newerAndroidActionsAreUnderstoodAndDeviceStateStaysHere() {
        transfer.apply(read("""{"prefs":{"three_finger_tap":"hide_tabs","four_finger_tap":"toggle_eraser",
            "keep_screen_on":true,"open_in_tabs":false,"scroll_momentum":false},"canvas_minimap":false,
            "tools":{"shape":{"from_centre":true}}}"""))
        prefs.reload(); tools.reload()
        assertEquals(FingerAction.TABS, prefs.tap(3))
        assertEquals(FingerAction.ERASER, prefs.tap(4))
        assertTrue(prefs.keepAwake && tools.shapeConfig.fromCentre)
        assertFalse(prefs.tabsEnabled || prefs.momentum || prefs.minimap)
        transfer.export(zip)
        val json = json()
        assertFalse("keep_screen_on" in json || "canvas_minimap" in json)
        assertContains(json.substringAfter("\"ipad\":"), "\"four_finger_tap\":\"toggle_eraser\"")
    }

    @Test fun invalidContainersHeadersAndPayloadsDoNotTouchDefaults() {
        prefs.appearance = "dark"
        val valid = """{"format":"xnotes-settings","version":1,"settings":{"prefs":{"ui_appearance":"light"}}}"""
        fun refused(bytes: ByteArray) {
            fs.write(zip) { write(bytes) }
            assertNull(transfer.read(zip))
            assertEquals("dark", IosPreferencesState(defaults).appearance)
            assertTrue(fonts.all.isEmpty())
        }
        refused(valid.encodeToByteArray())
        for (bad in listOf("{}", "{", valid + "!", valid.replace("xnotes-settings", "other"),
            valid.replace(":1,", ":2,"), valid.replace(":1,", ":\"1\","), valid.replace(":1,", ":1,\"version\":1,"),
            valid.replace("\"settings\"", "\"wrong\""), valid.replace("\"settings\":{", "\"settings\":[{"))) {
            SettingsArchive.write(zip, bad.encodeToByteArray(), emptyList())
            refused(fs.read(zip) { readByteArray() })
        }
        val badFont = root / "bad.ttf"
        fs.write(badFont) { writeUtf8("not a font") }
        SettingsArchive.write(zip, valid.encodeToByteArray(), listOf(badFont))
        refused(fs.read(zip) { readByteArray() })
        SettingsArchive.write(zip, valid.encodeToByteArray(), emptyList())
        val good = fs.read(zip) { readByteArray() }
        assertNotNull(transfer.read(zip))
        refused(good.copyOf(good.size - 1))
        val central = good.size - 22 - 46 - "settings.json".length
        refused(good.copyOf().also { it[central + 16]++ }) // CRC
        refused(good.copyOf().also { it[central + 27] = 3 }) // more than 32 MiB
    }

    @Test fun traversalAndOversizedEntriesAreRefusedAndFailedWritesPreserveTheTarget() {
        val data = importFixture("regular.ttf")
        val path = root / "abc.ttf"
        fs.write(path) { write(data) }
        SettingsArchive.write(zip, importFixture("ipad-settings.json"), listOf(path))
        val clean = fs.read(zip) { readByteArray() }
        assertNotNull(transfer.read(zip))
        for (name in listOf("../.ttf", "..\\.ttf", "/xx.ttf")) {
            val changed = clean.copyOf()
            val needle = "fonts/abc.ttf".encodeToByteArray()
            for (i in 0..changed.size - needle.size) {
                if (needle.indices.all { changed[i + it] == needle[it] }) ("fonts/" + name).encodeToByteArray().copyInto(changed, i)
            }
            fs.write(zip) { write(changed) }
            assertNull(transfer.read(zip), name)
            assertFalse(fs.exists(root / ".ttf"))
            assertTrue(fonts.all.isEmpty())
        }
        fs.write(zip) { write(clean) }
        assertFails { SettingsArchive.write(zip, importFixture("ipad-settings.json"), listOf(root / "missing.ttf")) }
        assertContentEquals(clean, fs.read(zip) { readByteArray() })
        assertEquals(setOf(path, zip), fs.list(root).toSet())
    }

    @Test fun defaultsCanClearOptionalColorsAndZoomWithoutTouchingLocalViews() {
        transfer.export(zip)
        val backup = assertNotNull(transfer.read(zip))
        configure()
        views.save("one", NoteView(), NoteView(mode = ViewingMode.DOUBLE))
        defaults.setObject(listOf("local"), "home.pinnedFolders")
        transfer.apply(backup)
        prefs.reload(); tools.reload()
        assertNull(prefs.minZoom); assertNull(prefs.maxZoom)
        assertNull(tools.customColor); assertNull(tools.insertSpaceColor)
        assertEquals(ShapeConfig(), tools.shapeConfig)
        assertEquals(BoxDefaults(), tools.boxDefaults)
        assertEquals(TableDefaults(), tools.tableDefaults)
        assertEquals(ViewingMode.DOUBLE, views.load("one").mode)
        assertEquals("local", defaults.stringArrayForKey("home.pinnedFolders")?.single())
    }
}
