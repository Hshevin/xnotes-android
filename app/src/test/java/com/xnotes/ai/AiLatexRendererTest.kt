package com.xnotes.ai

import org.junit.Assert.*
import org.junit.Test

class AiLatexRendererTest {
    @Test fun boldFormulasParseInTheBundledRenderer() {
        val nodes = com.xnotes.platform.LatexInternals.parse("\\boldsymbol{x^2}")
        assertTrue(nodes.isNotEmpty())
        assertFalse(com.xnotes.platform.LatexInternals.ownColors(nodes))
    }
}
