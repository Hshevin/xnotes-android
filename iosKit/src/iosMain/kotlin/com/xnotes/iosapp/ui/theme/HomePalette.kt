package com.xnotes.iosapp.ui.theme

import androidx.compose.ui.graphics.Color

/** Android's monochrome home palette: a white (or dark grey) backdrop under white (or black) sheets, hairlines and dim text as shares of the foreground. */
internal class HomePalette private constructor(
    val backdrop: Color,
    val sheet: Color,
    val surface: Color,
    val border: Color,
    val text: Color,
    val textDim: Color,
    val selectionBackground: Color,
    val selectionForeground: Color,
    val paper: Color,
    val scrim: Color,
    val outline: Color,
) {
    companion object {
        // Backdrop 0%/12%, fill 6%/18%, hairline 14%/30%, secondary 62%, outline 54% of the foreground.
        private val light = HomePalette(
            backdrop = Color.White, sheet = Color.White, surface = Color(0xFFF0F0F0), border = Color(0xFFDBDBDB),
            text = Color.Black, textDim = Color(0xFF616161), selectionBackground = Color.Black, selectionForeground = Color.White,
            paper = Color.White, scrim = Color(0x52000000), outline = Color(0xFF757575),
        )
        private val dark = HomePalette(
            backdrop = Color(0xFF1F1F1F), sheet = Color.Black, surface = Color(0xFF2E2E2E), border = Color(0xFF4D4D4D),
            text = Color.White, textDim = Color(0xFF9E9E9E), selectionBackground = Color.White, selectionForeground = Color.Black,
            paper = Color.Black, scrim = Color(0x52000000), outline = Color(0xFF8A8A8A),
        )
        fun forTheme(dark: Boolean): HomePalette = if (dark) this.dark else light
    }
}
