package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.text.*
import com.xnotes.format.HelixTheme
import com.xnotes.kio.KFiles
import com.xnotes.kio.atomicWrite
import com.xnotes.nativelibs.TreeSitter
import com.xnotes.platform.ios.FlowCodeProvider
import com.xnotes.storage.ios.IosStorageLocations
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSBundle
import platform.Foundation.NSUserDefaults

internal object CodeColors {
    val languages = listOf("plain") + TreeSitter.languages().sorted()
    val store by lazy { CodeThemeStore(NSUserDefaults.standardUserDefaults, IosStorageLocations.`private` / "code.toml") }
    var enabled: Boolean
        get() = AppPreferences.codeHighlighting
        set(value) { AppPreferences.codeHighlighting = value }

    val themeName: String? get() = store.current?.name
    fun importTheme(bytes: ByteArray, name: String?): Boolean = store.importTheme(bytes, name)
    fun resetTheme() = store.reset()
    fun theme(dark: Boolean): HighlightTheme =
        store.current?.theme ?: if (dark) HighlightTheme.DARK else HighlightTheme.LIGHT

    fun active(dark: Boolean) = if (enabled) theme(dark) else null

    /** Snapshot the selected appearance before starting a private layout, including PDF export. */
    fun provider(dark: Boolean): FlowCodeProvider? = active(dark)?.let(::SnapshotCode)
}

internal class CodeThemeStore(private val defaults: NSUserDefaults, private val file: Path) {
    class Imported(val bytes: ByteArray, val name: String?, val theme: HighlightTheme)
    private val nameKey = "code_theme_name"
    private val fs = KFiles.system
    var current by mutableStateOf(runCatching {
        parse(fs.read(file) { readByteArray() }, defaults.stringForKey(nameKey))
    }.getOrNull())
        private set

    fun importTheme(bytes: ByteArray, name: String?): Boolean {
        val next = parse(bytes.copyOf(), name) ?: return false
        return runCatching { save(next) }.isSuccess
    }

    fun save(next: Imported) {
        atomicWrite(fs, file) { it.write(next.bytes) }
        defaults.setObject(next.name, nameKey)
        current = next
    }

    fun reset() {
        fs.delete(file)
        defaults.removeObjectForKey(nameKey)
        current = null
    }

    companion object {
        fun parse(bytes: ByteArray, name: String?): Imported? = runCatching {
            HelixTheme.parse(bytes.decodeToString(throwOnInvalidSequence = true))?.let { Imported(bytes, name, it) }
        }.getOrNull()
    }
}

internal object IosCodeHighlighter : CodeHighlighter {
    private class Query(val bytes: ByteArray, val names: Array<String>)
    private val queries = TreeSitter.languages().associateWith { language ->
        lazy {
            runCatching {
                val dir = checkNotNull(NSBundle.mainBundle.pathForResource("scm", ofType = null)).toPath()
                val bytes = KFiles.system.read(dir / "$language.scm") { readByteArray() }
                Query(bytes, checkNotNull(TreeSitter.captureNames(language, bytes)))
            }.getOrNull()
        }
    }

    override fun supports(language: String) = language in queries

    override fun highlight(text: String, language: String): List<HighlightSpan>? {
        val query = queries[language]?.value ?: return null
        val utf8 = text.encodeToByteArray()
        val raw = TreeSitter.highlight(language, utf8, query.bytes) ?: return null
        return highlightSpans(text, utf8.size, raw, query.names)
    }
}
