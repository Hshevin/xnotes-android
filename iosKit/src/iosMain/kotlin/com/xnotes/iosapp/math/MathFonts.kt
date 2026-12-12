// Same KaTeX font resources as defaultLatexFontFamilies(), loaded without a UI composition.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.xnotes.iosapp.math

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import com.hrm.latex.renderer.model.LatexFontFamilies
import kotlinx.coroutines.runBlocking
import latex.latex_renderer.generated.resources.*
import org.jetbrains.compose.resources.FontResource
import org.jetbrains.compose.resources.getFontResourceBytes
import org.jetbrains.compose.resources.getSystemResourceEnvironment

/** Materialize fonts and their metrics together before any page can be measured on a worker. */
internal fun mathFonts(): LatexFontFamilies = runBlocking {
    val environment = getSystemResourceEnvironment()
    suspend fun bytes(font: FontResource) = getFontResourceBytes(environment, font)
    fun font(name: String, data: ByteArray, bold: Boolean = false, italic: Boolean = false) =
        Font("katex_$name", data, if (bold) FontWeight.Bold else FontWeight.Normal,
            if (italic) FontStyle.Italic else FontStyle.Normal)
    val f = Res.font
    val main = bytes(f.katex_main_regular)
    val math = bytes(f.katex_math_italic)
    val ams = bytes(f.katex_ams_regular)
    val size1 = bytes(f.katex_size1_regular)
    val size2 = bytes(f.katex_size2_regular)
    val size3 = bytes(f.katex_size3_regular)
    val size4 = bytes(f.katex_size4_regular)
    LatexFontFamilies(
        main = FontFamily(
            font("main_regular", main),
            font("main_bold", bytes(f.katex_main_bold), bold = true),
            font("main_italic", bytes(f.katex_main_italic), italic = true),
            font("main_bolditalic", bytes(f.katex_main_bolditalic), bold = true, italic = true),
        ),
        math = FontFamily(
            font("math_italic", math, italic = true),
            font("math_bolditalic", bytes(f.katex_math_bolditalic), bold = true, italic = true),
        ),
        ams = FontFamily(font("ams", ams)),
        sansSerif = FontFamily(
            font("sansserif_regular", bytes(f.katex_sansserif_regular)),
            font("sansserif_bold", bytes(f.katex_sansserif_bold), bold = true),
            font("sansserif_italic", bytes(f.katex_sansserif_italic), italic = true),
        ),
        monospace = FontFamily(font("typewriter", bytes(f.katex_typewriter_regular))),
        caligraphic = FontFamily(
            font("caligraphic_regular", bytes(f.katex_caligraphic_regular)),
            font("caligraphic_bold", bytes(f.katex_caligraphic_bold), bold = true),
        ),
        fraktur = FontFamily(
            font("fraktur_regular", bytes(f.katex_fraktur_regular)),
            font("fraktur_bold", bytes(f.katex_fraktur_bold), bold = true),
        ),
        script = FontFamily(font("script", bytes(f.katex_script_regular))),
        size1 = FontFamily(font("size1", size1)), size2 = FontFamily(font("size2", size2)),
        size3 = FontFamily(font("size3", size3)), size4 = FontFamily(font("size4", size4)),
        mainBytes = main, mathBytes = math, amsBytes = ams,
        size1Bytes = size1, size2Bytes = size2, size3Bytes = size3, size4Bytes = size4,
    )
}
