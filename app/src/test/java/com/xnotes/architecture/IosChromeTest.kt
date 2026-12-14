package com.xnotes.architecture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** Chrome corners follow the corner style only when they go through uiShape. */
class IosChromeTest {
    @Test fun cornersFromTokensUseUiShape() {
        val root = listOf(File("../iosKit"), File("iosKit")).first { it.isDirectory }
        val direct = Regex("""RoundedCornerShape\((Space\.|HomeSize\.|MenuSize\.)""")
        val found = root.resolve("src/iosMain").walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line -> "${file.name}:${i + 1}".takeIf { direct.containsMatchIn(line) } }
        }.toList()
        assertEquals("Use uiShape(...) so the corner follows Preferences.", emptyList<String>(), found)
    }
}
