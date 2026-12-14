package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.pal.FontFace
import com.xnotes.core.text.TableBorders
import com.xnotes.core.text.TableDefaults
import com.xnotes.core.text.TableStyle
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.EraseMode
import com.xnotes.core.tools.InkPalette
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolDefaults
import com.xnotes.format.DocumentCodec
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.pen.pencil.PencilGesture
import com.xnotes.pen.pencil.PencilPreferredAction
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class ToolSettingsTest {
    private val suite = "xnotes-tools-${Uuids.random()}"
    private val store = NSUserDefaults(suiteName = suite)
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "tools-${Uuids.random()}"
    private var editor: InkEditor? = null

    @AfterTest fun cleanup() {
        editor?.releaseOwner(); fs.deleteRecursively(root)
        NSUserDefaults.standardUserDefaults.removePersistentDomainForName(suite)
    }

    @Test fun textAndTableDefaultsKeepColorsAlphaAndOptionalFields() {
        val tools = ToolSettings(store)
        val box = BoxDefaults(FontFace.SERIF, 19.25, Rgba(1, 2, 3), BoxStyle(Rgba(4, 5, 6, 7), black, 1.25, 11.0))
        val table = TableDefaults(5, 4, TableStyle(3.0, black, 1.5, TableBorders.HORIZONTAL, true, true, Rgba(4, 5, 6, 7)))
        tools.setBoxDefaults(box); tools.setTableDefaults(table)
        tools.setCodeLanguage(tools.codeLanguages.last())
        val again = ToolSettings(store)
        assertEquals(box, again.boxDefaults); assertEquals(table, again.tableDefaults)
        assertEquals(tools.codeLanguages.last(), again.codeLanguage)
        again.setBoxDefaults(BoxDefaults()); again.setTableDefaults(TableDefaults())
        again.setCodeLanguage("unknown")
        val factory = ToolSettings(store)
        assertEquals(BoxDefaults(), factory.boxDefaults); assertEquals(TableDefaults(), factory.tableDefaults)
        assertEquals("plain", factory.codeLanguage)
    }

    @Test fun swatchesAreAndroidsFirstFiveForTheTheme() {
        assertEquals(InkPalette.light, ToolSettings.swatches(dark = false))
        assertEquals(InkPalette.dark, ToolSettings.swatches(dark = true))
        val tools = ToolSettings(store)
        assertEquals(0, tools.colorIndex)
        tools.pickColor(3)
        assertEquals(InkPalette.light[3], tools.ink(dark = false))
        assertEquals(InkPalette.dark[3], tools.ink(dark = true), "a mode switch keeps the slot, as on Android")
        tools.pickColor(99); assertEquals(InkPalette.light.lastIndex, tools.colorIndex)
    }

    @Test fun penAndHighlighterKeepIndependentColoursUntilResetToDefault() {
        val tools = ToolSettings(store)
        val pen = Rgba(27, 50, 123)
        val marker = Rgba(255, 240, 85)
        tools.updateStroke(Tool.PEN) { copy(colorOverride = pen) }
        tools.updateStroke(Tool.HIGHLIGHTER) { copy(colorOverride = marker) }
        tools.pickColor(3)
        val again = ToolSettings(store)
        for (dark in listOf(false, true)) {
            assertEquals(pen, again.config(Tool.PEN, dark).rgba)
            assertEquals(marker, again.config(Tool.HIGHLIGHTER, dark).rgba)
        }
        again.updateStroke(Tool.PEN) { copy(colorOverride = null) }
        assertEquals(InkPalette.light[3], again.config(Tool.PEN, false).rgba)
        assertEquals(marker, again.config(Tool.HIGHLIGHTER, false).rgba)
    }

    @Test fun widthsColourAndEraserModeSurviveARelaunch() {
        val tools = ToolSettings(store)
        assertEquals(ToolDefaults.configFor(Tool.PEN).baseWidth, tools.width(Tool.PEN))
        tools.setWidth(Tool.PEN, 7.3); tools.setWidth(Tool.HIGHLIGHTER, 500.0); tools.setWidth(Tool.ERASER, 40.0)
        tools.setArea(true); tools.pickColor(2)
        val again = ToolSettings(store)
        assertEquals(7.0, again.width(Tool.PEN), "snapped to the Android whole-point grid")
        assertEquals(120.0, again.width(Tool.HIGHLIGHTER), "held inside the highlighter's range")
        assertEquals(40.0, again.width(Tool.ERASER))
        assertTrue(again.area); assertEquals(2, again.colorIndex)

        val pen = again.config(Tool.PEN, dark = false)
        assertEquals(7.0, pen.baseWidth); assertEquals(InkPalette.light[2], pen.rgba); assertTrue(pen.pressureEnabled)
        val marker = again.config(Tool.HIGHLIGHTER, dark = true)
        assertEquals(120.0, marker.baseWidth); assertEquals(InkPalette.dark[2], marker.rgba)
        assertEquals(ToolDefaults.configFor(Tool.HIGHLIGHTER).highlighterAlpha, marker.highlighterAlpha)
        val eraser = again.config(Tool.ERASER, dark = false)
        assertEquals(40.0, eraser.baseWidth); assertEquals(EraseMode.AREA, eraser.eraseMode)
        assertEquals(ToolDefaults.configFor(Tool.LASSO), again.config(Tool.LASSO, dark = false))
    }

    @Test fun perPenCalligraphyPressureMultiplierAndStrokeOptionsPersistIndependently() {
        val tools = ToolSettings(store)
        tools.updateStroke(Tool.CALLIGRAPHY) {
            copy(
                baseWidth = 9.0,
                pressureEnabled = false,
                pressureMinFactor = 0.25,
                directionStrength = 0.75,
                stabilize = true,
                stabilizeTrail = 12.0,
                stabilizeCrossover = 120.0,
                neon = true,
                neonStrength = 0.85,
                opacityEnabled = true,
                opacity = 0.65,
                scale = false,
                colorOverride = Rgba(12, 34, 56),
            )
        }
        tools.updateStroke(Tool.SPEED) { copy(speedStrength = 0.5, speedSmoothing = 0.8, speedTop = 0.9) }
        tools.updateStroke(Tool.TAPER) { copy(taperMinFactor = 0.2) }
        tools.updateStroke(Tool.DASHED) { copy(dashLength = 16.0, dashGap = 6.0) }
        tools.updateStroke(Tool.HIGHLIGHTER) { copy(highlighterInverse = true, scale = false, stabilize = true) }
        tools.setEraserScale(false)
        tools.setTapeScale(false)
        tools.setTapeColorOverride(Rgba(77, 88, 99))

        val again = ToolSettings(store)
        val cal = again.config(Tool.CALLIGRAPHY, dark = false)
        assertEquals(9.0, cal.baseWidth)
        assertFalse(cal.pressureEnabled)
        assertEquals(0.25, cal.pressureMinFactor, 1e-9)
        assertEquals(0.75, cal.directionStrength, 1e-9)
        assertTrue(cal.stabilize)
        assertEquals(12.0, cal.stabilizeTrail, 1e-9)
        assertEquals(120.0, cal.stabilizeCrossover, 1e-9)
        assertTrue(cal.neon)
        assertEquals(0.85, cal.neonStrength, 1e-9)
        assertTrue(cal.opacityEnabled)
        assertEquals(0.65, cal.opacity, 1e-9)
        assertFalse(cal.scale)
        assertEquals(Rgba(12, 34, 56), cal.colorOverride)
        assertEquals(Rgba(12, 34, 56), cal.rgba)

        // Regular pen remains independent of calligraphy edits.
        val pen = again.config(Tool.PEN, dark = false)
        assertTrue(pen.pressureEnabled)
        assertFalse(pen.stabilize)
        assertFalse(pen.neon)
        assertTrue(pen.scale)
        assertNull(pen.colorOverride)

        val speed = again.config(Tool.SPEED, dark = false)
        assertEquals(0.5, speed.speedStrength, 1e-9)
        assertEquals(0.8, speed.speedSmoothing, 1e-9)
        assertEquals(0.9, speed.speedTop, 1e-9)
        assertEquals(0.2, again.config(Tool.TAPER, dark = false).taperMinFactor, 1e-9)
        val dashed = again.config(Tool.DASHED, dark = false)
        assertEquals(16.0, dashed.dashLength, 1e-9)
        assertEquals(6.0, dashed.dashGap, 1e-9)
        val hl = again.config(Tool.HIGHLIGHTER, dark = false)
        assertTrue(hl.highlighterInverse && hl.stabilize)
        assertFalse(hl.scale)
        assertFalse(again.config(Tool.ERASER, dark = false).scale)
        val tape = again.config(Tool.TAPE, dark = false)
        assertFalse(tape.scale)
        assertEquals(Rgba(77, 88, 99), tape.rgba)
        assertEquals(Rgba(77, 88, 99), tape.colorOverride)
    }

    @Test fun legacySharedPenKeysMigrateOnRead() {
        store.setDouble(8.0, "width.calligraphy")
        store.setBool(true, "penNeon")
        store.setBool(true, "penStabilize")
        store.setBool(true, "highlighterStraight")
        store.setDouble(0.55, "highlighterAlpha")

        val migrated = ToolSettings(store)
        val cal = migrated.config(Tool.CALLIGRAPHY, dark = false)
        assertEquals(8.0, cal.baseWidth)
        assertTrue(cal.neon && cal.stabilize)
        val hl = migrated.config(Tool.HIGHLIGHTER, dark = false)
        assertTrue(hl.straightLine)
        assertEquals(0.55, hl.highlighterAlpha, 1e-9)
    }

    @Test fun aStrokeTakesThePickedInkAndWidthAndThePencilPaletteOpensTheToolsPopup() {
        fs.createDirectories(root / "Documents")
        val path = root / "Documents" / "ink.xnote"
        fs.write(path) { DocumentCodec(CgImageCodec, CgTextMeasurer).write(Document(mutableListOf(Page(100.0, 100.0))), this) }
        val opened = assertIs<LiteOpen.Opened>(LiteStore(fs, root / "Documents", root / "Private", CgImageCodec, CgTextMeasurer).open(path))
        val model = InkEditor(opened.session, SaveWorker.Inline) {}.also { editor = it }
        model.dark = true
        val before = model.tools.colorIndex to model.tools.width(Tool.PEN)
        try {
            model.tools.pickColor(1); model.tools.setWidth(Tool.PEN, 6.0)
            val space = object : InkSpace {
                override val origin = Pt.ZERO
                override val zoom = 1.0
                override fun paper(page: Int) = Rect(0.0, 0.0, 100.0, 100.0)
                override fun pageAt(content: Pt) = 0.takeIf { paper(0).contains(content) }
                override fun hasPage(page: Int) = page == 0
                override fun writable(page: Int) = page == 0
                override fun toPage(page: Int, content: Pt) = content
                override fun fromPage(page: Int, local: Pt) = local
                override fun night(page: Int) = false
            }
            fun sample(y: Double) = com.xnotes.pen.pencil.PencilSample(10.0, y, y / 1000, 1.0, 1.0, null, false)
            InkGesture(model, space, false).apply { begin(sample(10.0)); finish(listOf(sample(60.0)), false) }
            val stroke = model.session.note!!.pages[0].items.single() as Stroke
            assertEquals(InkPalette.dark[1], stroke.config.rgba); assertEquals(6.0, stroke.config.baseWidth)

            model.gesture(PencilGesture.DOUBLE_TAP, PencilPreferredAction.SHOW_CONTEXTUAL_PALETTE)
            assertEquals(ToolPopup.PEN, model.popup)
            model.gesture(PencilGesture.DOUBLE_TAP, PencilPreferredAction.SHOW_CONTEXTUAL_PALETTE)
            assertNull(model.popup)
            model.select(Tool.LASSO)
            model.gesture(PencilGesture.DOUBLE_TAP, PencilPreferredAction.SHOW_CONTEXTUAL_PALETTE)
            assertEquals(ToolPopup.SETTINGS, model.popup)
            model.select(Tool.ERASER); assertNull(model.popup, "changing tools closes the popup")
        } finally {
            model.tools.pickColor(before.first); model.tools.setWidth(Tool.PEN, before.second)
        }
    }
}
