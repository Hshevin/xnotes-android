package com.xnotes.ui.theme

import com.xnotes.core.model.Rgba
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The iPad keeps its own copy of the monochrome colours, since it cannot see this module. This holds the
 * copy to Android's, read from the source so it runs without a simulator.
 */
class IosPaletteTest {
    private val theme = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        .resolve("iosKit/src/iosMain/kotlin/com/xnotes/iosapp/ui/theme")

    private fun colors(file: String, dark: Boolean): Map<String, String> {
        val name = if (dark) "dark" else "light"
        val body = Regex("private val $name = \\w+\\((.*?)\\n {8}\\)", RegexOption.DOT_MATCHES_ALL)
            .find(theme.resolve(file).readText())!!.groupValues[1]
        return Regex("(\\w+) = (Color\\.White|Color\\.Black|Color\\(0xFF([0-9A-F]{6})\\))").findAll(body).associate { match ->
            match.groupValues[1] to when (match.groupValues[2]) {
                "Color.White" -> "FFFFFF"
                "Color.Black" -> "000000"
                else -> match.groupValues[3]
            }
        }
    }

    private fun Rgba.hex() = "%02X%02X%02X".format(r, g, b)

    @Test
    fun theIpadDrawsItsChromeInAndroidsTones() {
        for (dark in listOf(false, true)) {
            val android = monochromePalette(dark)
            // What lies behind the pages: white under light, where hairlines mark each sheet.
            val desk = if (dark) android.bg else android.materialColors.surface
            val shared = mapOf(
                "border" to android.border, "text" to android.text,
                "selectionBackground" to android.selectionBackground, "selectionForeground" to android.selectionForeground,
            )
            val home = shared + mapOf(
                "backdrop" to desk, "sheet" to android.panel, "surface" to android.surface, "textDim" to android.textDim,
                "paper" to android.paper, "outline" to android.materialColors.outline,
            )
            val toolbar = shared + mapOf(
                "menu" to android.panel, "fill" to android.surface, "raised" to android.surfaceHi, "secondary" to android.textDim,
                "desk" to desk, "strip" to android.bg,
            )
            for ((file, expected) in listOf("HomePalette.kt" to home, "ToolbarPalette.kt" to toolbar)) {
                val ours = colors(file, dark)
                for ((name, color) in expected) {
                    assertEquals("$file, ${if (dark) "dark" else "light"}: set $name to Android's monochromePalette colour", color.hex(), ours[name])
                }
            }
        }
    }
}
