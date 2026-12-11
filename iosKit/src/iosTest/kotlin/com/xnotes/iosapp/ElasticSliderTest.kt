package com.xnotes.iosapp

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ElasticSliderTest {
    @Test fun rawFractionPreservesOvershootBeyondTrackBounds() {
        assertEquals(0f, SliderSpringMath.rawFraction(10f, 10f, 110f), 1e-5f)
        assertEquals(1f, SliderSpringMath.rawFraction(110f, 10f, 110f), 1e-5f)
        assertEquals(-0.5f, SliderSpringMath.rawFraction(-40f, 10f, 110f), 1e-5f)
        assertEquals(1.5f, SliderSpringMath.rawFraction(160f, 10f, 110f), 1e-5f)
        assertEquals(0f, SliderSpringMath.rawFraction(50f, 10f, 10f), 1e-5f)
    }

    @Test fun rubberBandIsSymmetricMonotonicAndStrictlyBounded() {
        val cap = 18f
        assertEquals(0f, SliderSpringMath.rubberBandPx(0f, cap))
        val small = SliderSpringMath.rubberBandPx(10f, cap)
        val medium = SliderSpringMath.rubberBandPx(40f, cap)
        val huge = SliderSpringMath.rubberBandPx(2000f, cap)
        assertTrue(small > 0f)
        assertTrue(medium > small)
        assertTrue(huge > medium)
        assertTrue(huge <= cap + 1e-4f)

        val negSmall = SliderSpringMath.rubberBandPx(-10f, cap)
        assertEquals(-small, negSmall, 1e-5f)
    }

    @Test fun overshootHandlesBothTrackEndsAndInternalDynamicLimits() {
        val left = 20f
        val right = 220f
        val cap = 18f

        // Settled right on the finger inside the track -> zero overshoot.
        assertEquals(0f, SliderSpringMath.overshootPx(120f, 0.5f, left, right, cap), 1e-5f)

        // Dragging past the left or right track end produces negative / positive bounded stretch.
        val pastLeft = SliderSpringMath.overshootPx(-30f, 0f, left, right, cap)
        val pastRight = SliderSpringMath.overshootPx(280f, 1f, left, right, cap)
        assertTrue(pastLeft < 0f && abs(pastLeft) < cap)
        assertTrue(pastRight > 0f && pastRight < cap)

        // Dynamic internal limit (e.g. crop margin capped at 0.4 while finger drags to 0.8) stretches gently right.
        val cappedRight = SliderSpringMath.overshootPx(180f, 0.4f, left, right, cap)
        assertTrue(cappedRight > 0f && cappedRight < cap)

        // Track extension stays smaller than thumb overshoot and preserves sign.
        assertTrue(SliderSpringMath.trackExtensionPx(pastRight) in 0f..pastRight)
        assertTrue(SliderSpringMath.trackExtensionPx(pastLeft) in pastLeft..0f)
    }
}
