package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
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
        for (id in 1L..2L) {
            val shifted = strip.dragged(id, 100f, 100f)
            assertEquals(listOf(3L, 1L, 2L, 4L), shifted.order)
            assertEquals(strip, shifted.dragged(id, -100f, 100f))
            assertEquals(strip, strip.dragged(id, 40f, 100f))
        }
        assertEquals(strip, strip.dragged(3L, -80f, 100f))
        assertEquals(listOf(3L, 1L, 2L, 4L), strip.dragged(3L, -110f, 100f).order)
    }
}
