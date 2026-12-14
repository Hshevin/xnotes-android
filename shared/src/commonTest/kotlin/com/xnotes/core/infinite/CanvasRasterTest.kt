package com.xnotes.core.infinite

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CanvasRasterTest {
    @Test fun smallZoomChangesShareTheSameResolution() {
        assertEquals(256, CanvasRaster.edge(129.0))
        assertEquals(256, CanvasRaster.edge(255.9))
        assertEquals(256, CanvasRaster.edge(256.0))
        assertEquals(512, CanvasRaster.edge(256.1))
        assertEquals(4096, CanvasRaster.edge(Double.MAX_VALUE))
    }

    @Test fun smallThumbnailsLeaveRoomForOneDetailedPage() {
        val targets = List(200) { 128 } + 4096
        assertEquals(4096, CanvasRaster.limit(targets))
        assertEquals(2048, CanvasRaster.limit(targets + 4096))
    }

    @Test fun previousZoomCannotKeepTheNewMainPictureBlurry() {
        for ((count, previous, detail) in listOf(Triple(3, 2048, 4096), Triple(21, 1024, 2048))) {
            val targets = (0 until count).associateWithTo(mutableMapOf()) { 128 }
            targets[count] = detail
            CanvasRaster.fit(targets) { if (it == count) 0 else previous }
            assertEquals(detail, targets[count])
            assertTrue(targets.values.sumOf { 4L * it * it } <= CanvasRaster.BUDGET_BYTES)
            assertTrue(targets.values.contains(previous))
            assertTrue(targets.values.contains(128))
        }
    }

    @Test fun denseViewsFitTheBudgetEvenWhenItRequiresGoingBelowTheNormalMinimum() {
        for (count in listOf(2, 25, 200, 4096)) {
            val targets = List(count) { 4096 }
            val cap = CanvasRaster.limit(targets)
            val bytes = 4L * cap * cap * count
            assertTrue(bytes <= CanvasRaster.BUDGET_BYTES)
            assertTrue(bytes * 4 > CanvasRaster.BUDGET_BYTES)
        }
    }
}
