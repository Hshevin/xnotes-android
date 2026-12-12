package com.xnotes.ui.theme

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Kotlin/Native may wrap the same system object afresh each time iOS hands it over, so `===` on one is
 * false even for the very same object: the canvas never coasted and autoscroll never moved for it.
 */
class IosObjectIdentityTest {
    private val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
    private val handedOver = Regex("""\b(\w+): (?:platform\.\w+\.)?(?:UI|CA|NS)[A-Z]\w*""")

    @Test
    fun systemObjectsHandedOverAreComparedByEquality() {
        val wrong = listOf("iosKit/src/iosMain", "shared/src/iosMain").flatMap { root ->
            repo.resolve(root).walk().filter { it.extension == "kt" }.flatMap { file ->
                val lines = file.readLines()
                // Only parameters of functions: a value this code made and kept is the same Kotlin object.
                val names = lines.filter { "fun " in it }.flatMap { handedOver.findAll(it).map { m -> m.groupValues[1] } }.toSet()
                lines.mapIndexedNotNull { index, line ->
                    val compared = Regex("""(\w+)\)? [!=]== (\w+)""").findAll(line).flatMap { it.groupValues.drop(1) }
                    "${file.relativeTo(repo)}:${index + 1}  ${line.trim()}".takeIf { compared.any { it in names } }
                }
            }
        }
        assertTrue("Compare system objects with == or !=, not === or !==:\n" + wrong.joinToString("\n"), wrong.isEmpty())
    }
}
