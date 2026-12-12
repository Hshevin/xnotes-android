package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.tabs.StripLayout
import com.xnotes.core.tabs.TabStrip
import com.xnotes.kio.Uuids
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class ReadingBehaviorTest {
    @Test fun screenSleepIsRestoredOnlyWhenLastActiveWindowReleasesIt() {
        for (prior in listOf(false, true)) {
            var awake = prior
            val updates = mutableListOf<Boolean>()
            val owners = IdleTimerOwners({ awake }) { awake = it; updates += it }
            owners.update("a", true)
            owners.update("a", true)
            owners.update("b", true)
            owners.update("a", false)
            owners.update("gone", false)
            assertTrue(awake)
            owners.update("b", false)
            assertEquals(listOf(true, prior), updates)
            assertEquals(prior, awake)
        }
    }

    @Test fun inertialScrollTravelDoesNotDependOnFrameRate() {
        val initial = Pt(700.0, -900.0)
        val expected = coastStep(initial, 1.0)
        for (rate in listOf(60, 120)) {
            var total = Pt.ZERO
            var v = initial
            repeat(rate) {
                val step = coastStep(v, 1.0 / rate)
                assertTrue(step.remaining.length() < v.length())
                total += step.offset
                v = step.remaining
            }
            assertTrue((total - expected.offset).length() < 0.00001)
            assertTrue((v - expected.remaining).length() < 0.00001)
        }
    }

    @Test fun eachTapActionIsIndependentAndReadingPreferencesSurviveRestartAndReset() {
        val suite = Uuids.random()
        val defaults = NSUserDefaults(suiteName = suite)
        try {
            val prefs = IosPreferencesState(defaults)
            prefs.updateTap(2, FingerAction.UNDO)
            prefs.updateTap(3, FingerAction.REDO)
            prefs.updateTap(4, FingerAction.TABS)
            prefs.updateMomentum(false)
            prefs.updateKeepAwake(true)
            prefs.updateMinimap(false)
            val loaded = IosPreferencesState(defaults)
            assertFalse(loaded.momentum)
            assertFalse(loaded.minimap)
            assertTrue(loaded.keepAwake)
            assertEquals(listOf(FingerAction.UNDO, FingerAction.REDO, FingerAction.TABS), (2..4).map(loaded::tap))
            loaded.reset()
            val reset = IosPreferencesState(defaults)
            assertTrue(reset.momentum && reset.minimap && !reset.keepAwake)
            assertTrue((1..5).all { reset.tap(it) == FingerAction.NONE })
        } finally { defaults.removePersistentDomainForName(suite) }
    }

    @Test fun draggingEitherTabOfAPairCountsThePairAsOneUnit() {
        val strip = TabStrip(listOf(1L, 2L, 3L, 4L), mapOf(1L to 2L), 1L, 2L)
        val layout = StripLayout(0f, 0f, 0f, 100f, 100f)
        val track = TabTrack(strip, layout, 400f)
        for (id in 1L..2L) {
            val shifted = track.reordered(id, 100f)
            assertEquals(listOf(3L, 1L, 2L, 4L), shifted.order)
            assertEquals(strip, TabTrack(shifted, layout, 400f).reordered(id, -100f))
            assertEquals(strip, track.reordered(id, 40f))
        }
        assertEquals(strip, track.reordered(3L, -80f))
        assertEquals(listOf(3L, 1L, 2L, 4L), track.reordered(3L, -110f).order)
    }
    @Test fun simultaneousFingerCountCannotDropWhenTheFirstFingerStartsDrawing() {
        val sequence = TapContacts()
        for (fingers in 2..4) {
            for (n in 0 until fingers) sequence.joined(n, direct = true, occupied = n == 1)
            assertTrue(sequence.accepts(fingers))
            assertFalse(sequence.accepts(fingers - 1))
        }
        sequence.joined(0, direct = false, occupied = false)
        sequence.joined(1, direct = true, occupied = true)
        assertFalse(sequence.accepts(2))
        sequence.joined(0, direct = true, occupied = true)
        sequence.joined(1, direct = true, occupied = false)
        assertFalse(sequence.accepts(2))
    }

    @Test fun rulerOnlyTakesFirstContactsOnItsBandAndPreventsTapShortcuts() {
        val ruler = RulerGuide().apply { toggle(); layout(600.0, 450.0) }
        val a = ruler.band.center
        val b = a + Pt(30.0, 5.0)
        val outside = a + Pt(0.0, 160.0)
        assertFalse(ruler.canStartFingers(listOf(a), anyAlreadyDown = true))
        assertFalse(ruler.canStartFingers(listOf(a, outside), false))
        assertFalse(ruler.canStartFingers(listOf(outside, a), false))
        assertTrue(ruler.canStartFingers(listOf(a, b), false))
        val sequence = TapContacts()
        sequence.joined(0, true, false)
        sequence.consumed()
        sequence.joined(1, true, true)
        assertFalse(sequence.accepts(2))
        val handle = ruler.band.handleCenters(ruler.handleDistance).first()
        assertTrue(ruler.begin(handle, false, 10))
        assertFalse(ruler.pair(handle, b, 11))
        ruler.move(a + Pt(0.0, 120.0), b, 20)
        assertEquals(a, ruler.band.center)
        ruler.finish(false)
        assertTrue(ruler.begin(a, false, 40))
        assertTrue(ruler.pair(a, b, 41))
        ruler.resumeSingle(b)
        ruler.move(b + Pt(12.0, 15.0), null, 45)
        assertEquals(a + Pt(12.0, 15.0), ruler.band.center)
        ruler.finish(true)
        assertEquals(a, ruler.band.center)
    }

    @Test fun rulerForBothViewsLocksMovesRotatesAndRollsBackInterruptedTransforms() {
        val guide = RulerGuide()
        guide.toggle()
        guide.layout(900.0, 600.0)
        val original = guide.band.center
        assertTrue(guide.begin(original, false, 0))
        guide.move(original + Pt(50.0, 10.0), null, 30)
        assertEquals(original + Pt(50.0, 10.0), guide.band.center)
        guide.finish(true)
        assertEquals(original, guide.band.center)
        guide.toggleLock(com.xnotes.canvas.RulerButton.LOCK_POS)
        assertTrue(guide.begin(original, false, 100))
        guide.pair(original, original + Pt(80.0, 0.0), 100)
        guide.move(original + Pt(15.0, 20.0), original + Pt(16.0, 100.0), 140)
        assertEquals(original, guide.band.center)
        assertEquals(kotlin.math.PI / 2, guide.band.angleRad, 0.000001)
        guide.finish(false)
        guide.toggleLock(com.xnotes.canvas.RulerButton.LOCK_ANGLE)
        guide.toggleLock(com.xnotes.canvas.RulerButton.LOCK_POS)
        assertTrue(guide.begin(original, false, 200))
        guide.pair(original, original + Pt(0.0, 80.0), 200)
        guide.move(original, original + Pt(80.0, 0.0), 230)
        assertEquals(kotlin.math.PI / 2, guide.band.angleRad, 0.000001)
        assertNotEquals(original, guide.band.center)
        guide.finish(false)
    }
}
