package com.xnotes.architecture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** SettingsTransferTest enumerates the delegates at runtime. Account for direct defaults writes too. */
class IosSettingsKeysTest {
    private val portable = mapOf(
        "HomeState.kt" to setOf("LAYOUT", "SORT", "DESCENDING", "GROUP", "VIEW_BLOB"),
        "NoteView.kt" to setOf("DEFAULTS"),
        "CodeColors.kt" to setOf("nameKey"),
    )
    private val local = mapOf(
        "HomeState.kt" to setOf("RAIL", "keyPrefix + LAST_FOLDER", "keyPrefix + PINNED", "keyPrefix + RECENTS", "keyPrefix + FOLDER_VIEWS"),
        "NoteView.kt" to setOf("NOTE + document"),
        "ZoteroPane.kt" to setOf("PREF_SELECTED", "PREF_EXPANDED", "PREF_TREE_HIDDEN"),
        "WindowTray.kt" to setOf("key"),
        "WindowWorkspace.kt" to setOf("layoutKey", "ratioKey"),
        "SceneCoordination.kt" to setOf("key(sceneId)", "key(sceneId) + \".id\""),
        "DocumentTabs.kt" to setOf("key", "\"\$key.pairs\"", "\"\$key.hidden\""),
        "Playback.kt" to setOf("key"),
    )

    @Test fun everyDirectDefaultsWriteHasAnExplicitDestination() {
        val root = listOf(File("../iosKit"), File("iosKit")).first { it.isDirectory }
        val actual = mutableMapOf<String, MutableSet<String>>()
        val setter = Regex("""\.(?:setObject|setBool|setInteger|setDouble|setFloat|setURL)\(""")
        for (file in root.resolve("src/iosMain").walkTopDown().filter { it.extension == "kt" }) {
            val text = file.readText()
            if ("NSUserDefaults" !in text) continue
            for (line in text.lineSequence().filter(setter::containsMatchIn)) {
                val key = line.substringAfterLast(',').substringBeforeLast(')').trim()
                actual.getOrPut(file.name) { mutableSetOf() }.add(key)
            }
        }
        val expected = (portable.keys + local.keys).associateWith { portable[it].orEmpty() + local[it].orEmpty() }
        assertEquals("Use KeptSettings, or classify the new key in IosSettingsKeysTest.portable/local and SettingsTransferTest.", expected, actual)
    }
}
