package com.xnotes.iosapp

import com.xnotes.core.model.Rgba
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class NoteViewTest {
    private val suite = "note-view-test"
    private val store = NSUserDefaults(suiteName = suite)
    @BeforeTest @AfterTest fun clear() { store.removePersistentDomainForName(suite) }

    @Test fun eachNoteKeepsItsOwnChangesOverDefaultsThatStillApply() {
        val views = NoteViews(store)
        assertEquals(NoteView(), views.load("a"))
        views.save("a", NoteView(), NoteView(mode = ViewingMode.DOUBLE, multiply = Rgba(244, 232, 204)))
        assertEquals(NoteView(), views.load("b"))
        views.defaults = NoteView(scrollbar = true, invert = 80)
        val kept = NoteViews(store).load("a")
        assertEquals(NoteView(ViewingMode.DOUBLE, scrollbar = true, invert = 80, multiply = Rgba(244, 232, 204)), kept)
        views.reset("a")
        assertEquals(views.defaults, views.load("a"))
    }

    @Test fun damagedValuesFallBackAndTheOldFilterChoiceCarriesOver() {
        store.setObject(mapOf("mode" to "TRIPLE", "contrast" to "many", "sepia" to "900", "screen" to "1 2"), "note.view.a")
        assertEquals(NoteView(sepia = 200), NoteViews(store).load("a"))
        store.setObject("dark_invert", "note.pdfFilterPreset")
        assertTrue(NoteViews(store).defaults.pdfFilter.lightensBlack)
    }

    @Test fun zoomLimitsNeverCross() {
        val prefs = IosPreferencesState(store)
        prefs.updateZoomLimits(50, 400, minMoved = true)
        prefs.updateZoomLimits(500, prefs.maxZoom, minMoved = true)
        assertEquals(500 to 500, prefs.minZoom to prefs.maxZoom)
        prefs.updateZoomLimits(prefs.minZoom, 100, minMoved = false)
        assertEquals(100 to 100, IosPreferencesState(store).let { it.minZoom to it.maxZoom })
    }
}
