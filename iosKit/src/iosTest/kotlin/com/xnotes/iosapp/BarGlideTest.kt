package com.xnotes.iosapp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BarGlideTest {
    private fun BarTurn.stand(vararg pieces: Pair<String, Float>) = pieces.forEach { (key, x) ->
        enter(key) {}
        place(key, Offset(x, 0f))
    }

    @Test fun theFirstBarJustStands() {
        assertEquals(1f, BarGlide().next(false).progress.value)
    }

    /** Switching back and forth, a button the last bar lacked fades in every time, not only the first. */
    @Test fun onlyTheLastBarIsRemembered() {
        val glide = BarGlide()
        glide.next(false).stand("pen" to 10f, "insert_space" to 50f)
        val canvas = glide.next(false).apply { stand("pen" to 20f, "map" to 5f) }
        assertEquals(setOf("pen", "insert_space"), canvas.before.keys)
        val note = glide.next(false)
        assertEquals(setOf("pen", "map"), note.before.keys)
        assertEquals(0f, note.progress.value)
    }

    /** Cut short, a glide is taken up from where the button is seen. */
    @Test fun aSwitchMidwayStartsFromWhereTheButtonIs() {
        val glide = BarGlide()
        glide.next(false).stand("pen" to 10f)
        glide.next(false).stand("pen" to 90f)
        assertEquals(Offset(10f, 0f), glide.next(false).before.getValue("pen").at)
    }

    @Test fun aPieceTakenOffABarThatStayedIsForgottenButAWholeBarLeavingIsNot() {
        val glide = BarGlide()
        val bar = glide.next(false).apply { stand("pen" to 10f, "map" to 50f) }
        bar.leave("map")
        assertEquals(setOf("pen"), bar.standing().keys)
        bar.leave("pen")
        assertEquals(setOf("pen", "map"), bar.standing().keys)
    }

    @Test fun aBarTurnedTheOtherWayOrClearedStartsAfresh() {
        val glide = BarGlide()
        glide.next(false).stand("pen" to 10f)
        assertTrue(glide.next(true).before.isEmpty())
        glide.next(false).stand("pen" to 10f)
        glide.clear()
        assertTrue(glide.next(false).before.isEmpty())
        assertEquals(1f, glide.next(false).progress.value)
    }

    @Test fun floatingPillExtentGlidesFromOldWidthAndResetsOnStyleChange() {
        val glide = BarGlide()
        val first = glide.next(vertical = false, floating = true).apply {
            stand("pen" to 100f)
            extent = 1240f
        }
        assertEquals(1240f, first.animatedExtent(1240f, 1f), 1e-3f)

        val second = glide.next(vertical = false, floating = true).apply {
            stand("pen" to 60f)
            extent = 1350f
        }
        assertEquals(1240f, second.beforeExtent)
        assertEquals(1240f, second.animatedExtent(1350f, 0f), 1e-3f)
        val mid = second.animatedExtent(1350f, 0.5f)
        assertTrue(mid > 1250f && mid < 1350f)
        assertEquals(1350f, second.animatedExtent(1350f, 1f), 1e-3f)

        // Switching midway carries the current live extent (still 1240 at progress=0) into the reversal.
        val reversed = glide.next(vertical = false, floating = true)
        assertEquals(1240f, reversed.beforeExtent)

        // Toggling from floating to docked drops the floating pill extent memory.
        val docked = glide.next(vertical = false, floating = false)
        assertNull(docked.beforeExtent)
    }

    @Test fun scrolledOffPiecesKeepPositionForGlidingButAreMarkedNotVisibleForGhosts() {
        val glide = BarGlide()
        val first = glide.next(vertical = false, floating = true).apply {
            viewport = Rect(0f, 0f, 500f, 60f)
            enter("pen") {}
            place("pen", Offset(100f, 0f), Offset(52f, 52f))
            enter("offscreen") {}
            place("offscreen", Offset(520f, 0f), Offset(52f, 52f))
        }
        val standing = first.standing()
        assertTrue(standing.getValue("pen").visible)
        assertFalse(standing.getValue("offscreen").visible)
        assertEquals(Offset(520f, 0f), standing.getValue("offscreen").at)
    }

    @Test fun slowFramesAreClampedSoAHitchNeverSwallowsTheGlide() {
        // A 200 ms main-thread stall on a document switch only advances by one clamped step (24 ms).
        val afterHitch = barGlideNextElapsed(0L, 200_000_000L, 340_000_000L)
        assertEquals(24_000_000L, afterHitch)
        // Normal 16 ms frames advance at real time and clamp cleanly at duration.
        val afterNormal = barGlideNextElapsed(afterHitch, 16_000_000L, 340_000_000L)
        assertEquals(40_000_000L, afterNormal)
        assertEquals(340_000_000L, barGlideNextElapsed(330_000_000L, 16_000_000L, 340_000_000L))
    }

    @Test fun scrollCarriesAcrossSameAxisSwitchesAndOnlyShiftsScrolledPieces() {
        val glide = BarGlide()
        var scrolled = 0
        val first = glide.next(false).apply {
            viewport = Rect(60f, 0f, 400f, 60f)
            bindScroll { scrolled }
            enter("back") {}
            place("back", Offset(4f, 0f), Offset(48f, 48f), scrolled = false)
            enter("pen") {}
            place("pen", Offset(100f, 0f), Offset(48f, 48f), scrolled = true)
            enter("undo") {}
            place("undo", Offset(450f, 0f), Offset(48f, 48f), scrolled = true)
        }
        // Scrolling 200 px shifts scrolled items into/out of the viewport while keeping leading fixed.
        scrolled = 200
        val second = glide.next(false)
        assertEquals(200, second.beforeScroll)
        assertEquals(Offset(4f, 0f), second.before.getValue("back").at)
        assertEquals(Offset(-100f, 0f), second.before.getValue("pen").at)
        assertFalse(second.before.getValue("pen").visible)
        assertEquals(Offset(250f, 0f), second.before.getValue("undo").at)
        assertTrue(second.before.getValue("undo").visible)

        first.unbindScroll()
        assertEquals(200, first.currentScroll())

        // Axis flip or clear resets carried scroll to 0.
        assertEquals(0, glide.next(true).beforeScroll)
        glide.clear()
        assertEquals(0, glide.next(false).beforeScroll)
    }

    @Test fun oldButtonsFadeOutAndNewOnesFadeInGradually() {
        assertEquals(listOf(1f, 0f), listOf(barFadeOut(0f), barFadeOut(1f)))
        assertEquals(listOf(0f, 1f), listOf(barFadeIn(0f), barFadeIn(1f)))
        assertTrue(barFadeOut(0.3f) in 0.1f..0.9f && barFadeIn(0.5f) in 0.1f..0.9f)
    }
}
