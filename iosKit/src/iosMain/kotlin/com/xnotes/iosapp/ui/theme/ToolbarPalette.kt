package com.xnotes.iosapp.ui.theme

import androidx.compose.ui.graphics.Color
import com.xnotes.core.model.AudioLook
import com.xnotes.core.model.Rgba

internal class ToolbarPalette private constructor(
    val selectionBackground: Color,
    val selectionForeground: Color,
    val secondary: Color,
    val disabled: Color,
    /** Floating menus and popups: their face, hairline edge, text and slider track. */
    val menu: Color,
    val border: Color,
    val text: Color,
    val fill: Color,
    /** A button raised off a [fill] card. */
    val raised: Color,
    /** Behind the pages: white in light, where a hairline marks each sheet, and dark grey round black paper. */
    val desk: Color,
    /** The tab strip above the white (or black) toolbar. */
    val strip: Color,
) {
    fun tint(selected: Boolean, enabled: Boolean): Color = when {
        !enabled -> disabled
        selected -> selectionForeground
        else -> secondary
    }

    companion object {
        // Android monochrome tones: 62% and 38% foreground for icons, 14%/30% hairlines, 6%/18% fills, 10%/26% raised, 4%/12% strip.
        private val light = ToolbarPalette(
            selectionBackground = Color.Black, selectionForeground = Color.White, secondary = Color(0xFF616161), disabled = Color(0xFF9E9E9E),
            menu = Color.White, border = Color(0xFFDBDBDB), text = Color.Black, fill = Color(0xFFF0F0F0),
            raised = Color(0xFFE6E6E6), desk = Color.White, strip = Color(0xFFF5F5F5),
        )
        private val dark = ToolbarPalette(
            selectionBackground = Color.White, selectionForeground = Color.Black, secondary = Color(0xFF9E9E9E), disabled = Color(0xFF616161),
            menu = Color.Black, border = Color(0xFF4D4D4D), text = Color.White, fill = Color(0xFF2E2E2E),
            raised = Color(0xFF424242), desk = Color(0xFF1F1F1F), strip = Color(0xFF1F1F1F),
        )
        fun forTheme(dark: Boolean): ToolbarPalette = if (dark) this.dark else light

        /** Monochrome audio pill palette; dark uses (1,1,1) for dark glyph/paper so NightInk never flips it. */
        fun audioLook(dark: Boolean): AudioLook = if (dark) {
            AudioLook.of(
                primary = Rgba(255, 255, 255),
                onPrimary = Rgba(1, 1, 1),
                primaryContainer = Rgba(68, 68, 68),
                onPrimaryContainer = Rgba(255, 255, 255),
                paper = Rgba(1, 1, 1),
            )
        } else {
            AudioLook.of(
                primary = Rgba(0, 0, 0),
                onPrimary = Rgba(255, 255, 255),
                primaryContainer = Rgba(225, 225, 225),
                onPrimaryContainer = Rgba(0, 0, 0),
                paper = Rgba(255, 255, 255),
            )
        }
    }
}
