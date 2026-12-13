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
        val cap = 120f
        assertEquals(0f, OverscrollMath.rubberBand(0f, cap))
        assertEquals(0f, OverscrollMath.inverseRubberBand(0f, cap))

        val small = OverscrollMath.rubberBand(40f, cap)
        val large = OverscrollMath.rubberBand(240f, cap)
        val huge = OverscrollMath.rubberBand(10000f, cap)
        assertTrue(small > 10f && large > small && huge > large)
        assertTrue(huge < cap)
        assertEquals(-small, OverscrollMath.rubberBand(-40f, cap), 1e-4f)

        assertEquals(40f, OverscrollMath.inverseRubberBand(small, cap), 1e-3f)
        assertEquals(-240f, OverscrollMath.inverseRubberBand(-large, cap), 1e-2f)
    }

    @Test fun releaseVelocityDampsOutwardPullAndBoundsInwardFlick() {
        // Still moving outward on release: strongly damped so the bar glides back smoothly without stalling.
        val outward = OverscrollMath.releaseVelocity(visualOffset = 50f, axisVelocity = 1200f)
        assertTrue(outward > 0f && outward <= OverscrollMath.MAX_OUTWARD_VELOCITY_PX)
        val outwardNeg = OverscrollMath.releaseVelocity(visualOffset = -50f, axisVelocity = -3000f)
        assertEquals(-OverscrollMath.MAX_OUTWARD_VELOCITY_PX, outwardNeg, 1e-4f)

        // Flicking back toward zero: preserved up to inward cap.
        val inward = OverscrollMath.releaseVelocity(visualOffset = 50f, axisVelocity = -200f)
        assertEquals(-200f, inward, 1e-4f)
        val fastInward = OverscrollMath.releaseVelocity(visualOffset = 50f, axisVelocity = -2000f)
        assertEquals(-OverscrollMath.MAX_INWARD_VELOCITY_PX, fastInward, 1e-4f)

        assertEquals(0f, OverscrollMath.releaseVelocity(visualOffset = 50f, axisVelocity = 0f))
    }

    @Test fun draggingPastBoundAccumulatesAndPullingBackUnwindsSmoothly() = runBlocking {
        val effect = SpringOverscrollEffect(vertical = false, maxPullPx = 120f, scope = this)

        // At left bound: performScroll consumes 0, so overscroll absorbs the pull.
        val consumed1 = effect.applyToScroll(Offset(60f, 0f), NestedScrollSource.UserInput) { Offset.Zero }
        assertEquals(Offset(60f, 0f), consumed1)
        val pulled = effect.visualOffset
        assertTrue(pulled > 20f && pulled < 120f)
        assertTrue(effect.isInProgress)

        // Pulling partway back reduces overscroll without passing delta to performScroll.
        var scrolled = Offset.Zero
        effect.applyToScroll(Offset(-20f, 0f), NestedScrollSource.UserInput) {
            scrolled = it
            it
        }
        assertEquals(Offset.Zero, scrolled)
        assertTrue(effect.visualOffset in 1f..pulled)

        // Pulling past zero unwinds overscroll to 0 and forwards the remaining delta to scroll.
        effect.applyToScroll(Offset(-70f, 0f), NestedScrollSource.UserInput) {
            scrolled = it
            it
        }
        assertEquals(0f, effect.visualOffset, 1e-4f)
        assertEquals(-30f, scrolled.x, 1e-3f)
        assertFalse(effect.isInProgress)
    }

    @Test fun verticalOverscrollTracksYAxisIndependently() = runBlocking {
        val effect = SpringOverscrollEffect(vertical = true, maxPullPx = 120f, scope = this)
        effect.applyToScroll(Offset(0f, -80f), NestedScrollSource.UserInput) { Offset.Zero }
        assertTrue(effect.visualOffset < -20f && abs(effect.visualOffset) < 120f)
    }
}
