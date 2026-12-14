package com.xnotes.gl

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GlRendererTest {
    @Test fun emptyFramesAndEarlierDrawsCannotAcknowledgeNewContent() {
        val renderer = GlRenderer()
        val seen = mutableListOf<String>()
        renderer.scene = object : GlScene {
            override fun onContextCreated(contextGen: Int) = Unit
            override fun drawContent(frame: FrameState) {
                seen.add("draw ${frame.widthPx}")
                if (frame.widthPx == 320) renderer.submit(frame.copy(widthPx = 960)) { seen.add("wide") }
            }
        }
        renderer.submit(FrameState.EMPTY) { seen.add("opening") }
        renderer.onDrawFrame(null)
        assertEquals(emptyList<String>(), seen)
        renderer.submit(FrameState.EMPTY.copy(widthPx = 320, heightPx = 480)) { seen.add("ink") }
        renderer.onDrawFrame(null)
        assertEquals(listOf("draw 320", "opening", "ink"), seen)
        renderer.onDrawFrame(null)
        assertEquals(listOf("draw 320", "opening", "ink", "draw 960", "wide"), seen)
    }
}
