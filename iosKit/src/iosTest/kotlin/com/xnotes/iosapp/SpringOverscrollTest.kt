package com.xnotes.iosapp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpringOverscrollTest {
    @Test fun rubberBandIsSymmetricBoundedAndInvertible() {
        val cap = 56f
        assertEquals(0f, OverscrollMath.rubberBand(0f, cap))
        assertEquals(0f, OverscrollMath.inverseRubberBand(0f, cap))

        val small = OverscrollMath.rubberBand(20f, cap)
        val large = OverscrollMath.rubberBand(200f, cap)
        val huge = OverscrollMath.rubberBand(5000f, cap)
        assertTrue(small > 0f && large > small && huge > large)
        assertTrue(huge <= cap + 1e-4f)
        assertEquals(-small, OverscrollMath.rubberBand(-20f, cap), 1e-4f)

        assertEquals(20f, OverscrollMath.inverseRubberBand(small, cap), 1e-3f)
        assertEquals(-200f, OverscrollMath.inverseRubberBand(-large, cap), 1e-2f)
    }

    @Test fun draggingPastBoundAccumulatesAndPullingBackUnwindsSmoothly() = runBlocking {
        val effect = SpringOverscrollEffect(vertical = false, maxPullPx = 56f, scope = this)

        // At left bound: performScroll consumes 0, so overscroll absorbs the pull.
        val consumed1 = effect.applyToScroll(Offset(40f, 0f), NestedScrollSource.UserInput) { Offset.Zero }
        assertEquals(Offset(40f, 0f), consumed1)
        val pulled = effect.visualOffset
        assertTrue(pulled > 10f && pulled < 56f)
        assertTrue(effect.isInProgress)

        // Pulling partway back reduces overscroll without passing delta to performScroll.
        var scrolled = Offset.Zero
        effect.applyToScroll(Offset(-15f, 0f), NestedScrollSource.UserInput) {
            scrolled = it
            it
        }
        assertEquals(Offset.Zero, scrolled)
        assertTrue(effect.visualOffset in 1f..pulled)

        // Pulling past zero unwinds overscroll to 0 and forwards the remaining delta to scroll.
        effect.applyToScroll(Offset(-50f, 0f), NestedScrollSource.UserInput) {
            scrolled = it
            it
        }
        assertEquals(0f, effect.visualOffset, 1e-4f)
        assertEquals(-25f, scrolled.x, 1e-3f)
        assertFalse(effect.isInProgress)
    }

    @Test fun verticalOverscrollTracksYAxisIndependently() = runBlocking {
        val effect = SpringOverscrollEffect(vertical = true, maxPullPx = 56f, scope = this)
        effect.applyToScroll(Offset(0f, -60f), NestedScrollSource.UserInput) { Offset.Zero }
        assertTrue(effect.visualOffset < -15f && abs(effect.visualOffset) < 56f)
    }
}
