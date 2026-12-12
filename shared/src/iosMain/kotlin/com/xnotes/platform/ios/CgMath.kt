@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.platform.ios

import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.MathTypesetter
import kotlin.concurrent.Volatile
import platform.CoreGraphics.CGContextRef

interface CgMathEngine : MathTypesetter {
    fun draw(cg: CGContextRef, latex: String, x: Double, baseline: Double, sizePt: Double, color: Rgba, display: Boolean): Boolean
}

object CgMath {
    @Volatile var engine: CgMathEngine? = null
}
