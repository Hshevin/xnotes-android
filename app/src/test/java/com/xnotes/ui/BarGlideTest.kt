package com.xnotes.ui

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BarGlideTest {
    private fun BarTurn.stand(vararg pieces: Pair<String, Float>) = pieces.forEach { (key, x) ->
        enter(key) {}
        place(key, Offset(x, 0f))
    }

    @Test fun theFirstBarJustStands() {
        assertEquals(1f, BarGlide().next(false).progress.value)
    }

    @Test fun onlyTheLastBarIsRemembered() {
        val glide = BarGlide()
        glide.next(false).stand("pen" to 10f, "space" to 50f)
        val canvas = glide.next(false).apply { stand("pen" to 20f, "layers" to 5f) }
        assertEquals(setOf("pen", "space"), canvas.before.keys)
        val note = glide.next(false)
        assertEquals(setOf("pen", "layers"), note.before.keys)
        assertEquals(0f, note.progress.value)
    }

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

    @Test fun aBarTurnedTheOtherWayStartsAfresh() {
        val glide = BarGlide()
        glide.next(false).stand("pen" to 10f)
        assertTrue(glide.next(true).before.isEmpty())
    }

    @Test fun scrollCarriesAcrossSameAxisSwitchesAndAdjustsStandingPositions() {
        val glide = BarGlide()
        var scrolled = 0
        val first = glide.next(false).apply {
            bindScroll { scrolled }
            stand("pen" to 100f, "undo" to 500f)
        }
        // User scrolls 240 px after layout without triggering a new child layout pass.
        scrolled = 240
        val second = glide.next(false)
        assertEquals(240, second.beforeScroll)
        assertEquals(Offset(-140f, 0f), second.before.getValue("pen").at)
        assertEquals(Offset(260f, 0f), second.before.getValue("undo").at)

        // Disposing the first bar snapshots its scroll even if detached before the next turn.
        first.unbindScroll()
        assertEquals(240, first.currentScroll())

        // Turning to a vertical bar resets scroll to 0.
        assertEquals(0, glide.next(true).beforeScroll)
    }

    @Test fun oldButtonsFadeOutAndNewOnesFadeInGradually() {
        assertEquals(listOf(1f, 0f), listOf(barFadeOut(0f), barFadeOut(1f)))
        assertEquals(listOf(0f, 1f), listOf(barFadeIn(0f), barFadeIn(1f)))
        assertTrue(barFadeOut(0.3f) in 0.1f..0.9f && barFadeIn(0.5f) in 0.1f..0.9f)
    }
}
