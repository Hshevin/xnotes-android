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

    @Test fun imagesAreKeptByDefaultAndThePerNoteChoiceOverridesTheDefault() {
        val views = NoteViews(store)
        val initial = views.load("note")
        assertTrue(initial.pdfFilter.keepImages)
        views.save("note", initial, initial.copy(keepImages = false))
        assertFalse(NoteViews(store).load("note").pdfFilter.keepImages)
        assertTrue(views.load("other").keepImages)
        views.defaults = initial.copy(keepImages = false)
        assertFalse(NoteViews(store).load("other").keepImages)
        views.save("note", views.load("note"), initial)
        assertTrue(views.load("note").keepImages)
        views.reset("note")
        assertFalse(views.load("note").keepImages)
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
