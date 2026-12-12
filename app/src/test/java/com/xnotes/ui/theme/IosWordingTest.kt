package com.xnotes.ui.theme

import com.xnotes.core.shapes.ConnectorPresets
import com.xnotes.core.shapes.CountKind
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapePresets
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** A key with no wording shows on the iPad as the key itself. Every key the code names must be in both tables. */
class IosWordingTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "iosKit").isDirectory }

    private val used: Map<String, String> = buildMap {
        File(root, "iosKit/src/iosMain").walk().filter { it.extension == "kt" }.forEach { file ->
            val source = file.readText()
            val calls = CALL.findAll(source).map { it.groupValues[1] } + BUTTON.findAll(source).map { it.value }
            for (call in calls) for (m in LITERAL.findAll(call)) put(m.groupValues[1], file.name)
        }
        for (page in ShapePresets.pages) { put("shape_page_${page.key}", "ShapePopup.kt"); page.presets.forEach { put("shape_${it.key}", "ShapePopup.kt") } }
        for (page in ConnectorPresets.pages) { put("conn_page_${page.key}", "ShapePopup.kt"); page.presets.forEach { put(it.key, "ShapePopup.kt") } }
        Head.entries.forEach { put("head_${it.id}", "ShapePopup.kt") }
        CountKind.entries.forEach { put("caption_${it.name.lowercase()}", "ShapePopup.kt") }
    }

    @Test fun everyKeyHasWordingInBothLanguages() {
        for (language in listOf("en", "zh-Hans")) {
            val table = File(root, "iosApp/XNotes/$language.lproj/Localizable.strings").readLines().mapNotNull { ENTRY.find(it)?.groupValues?.get(1) }
            assertEquals("$language: listed twice", emptyList<String>(), table.groupBy { it }.filterValues { it.size > 1 }.keys.toList())
            val missing = used.filterKeys { it !in table }.map { (key, file) -> "$key ($file)" }.sorted()
            assertEquals("$language: add these to Localizable.strings", emptyList<String>(), missing)
        }
    }

    private companion object {
        /** A lookup with everything it is handed, so both sides of a condition count; a key put together from parts does not. */
        val CALL = Regex("""\b(?:text|fmt)\(((?:[^()]|\([^()]*\))*)\)""")
        val BUTTON = Regex("""\b[A-Z_]+\("[a-z0-9_]+", XnotesIcons""")
        val LITERAL = Regex(""""([a-z][a-z0-9]*(?:_[a-z0-9]+)*)"(?! ?\+)""")
        val ENTRY = Regex("""^"([^"]+)" = """")
    }
}
