package com.xnotes.platform

import android.content.Context
import com.xnotes.core.text.CodeHighlighter
import com.xnotes.core.text.HighlightSpan
import com.xnotes.core.text.highlightSpans

/** The thin JNI surface over the vendored tree-sitter (see cpp/ts_jni.c). Stateless calls only. */
object TreeSitterNative {
    val loaded: Boolean = runCatching { System.loadLibrary("xnotests") }.isSuccess

    @JvmStatic external fun nativeHighlight(lang: String, textUtf8: ByteArray, scm: ByteArray): IntArray?

    @JvmStatic external fun nativeCaptureNames(lang: String, scm: ByteArray): Array<String>?
}

/**
 * Highlights code blocks with the bundled tree-sitter grammars and their bundled
 * .scm queries (colours come from the theme layer, not from here). Query bytes
 * and capture names cache per language. [highlight] parses the whole block per
 * call (blocks are small) and is meant for background threads.
 */
class TreeSitterHighlighter(private val context: Context) : CodeHighlighter {

    private class LangData(val scm: ByteArray, val names: Array<String>)

    private val cache = HashMap<String, LangData?>()

    override fun supports(language: String): Boolean =
        TreeSitterNative.loaded && language in SUPPORTED

    override fun highlight(text: String, language: String): List<HighlightSpan>? {
        if (!supports(language)) return null
        val data = synchronized(cache) { langData(language) } ?: return null
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val raw = TreeSitterNative.nativeHighlight(language, utf8, data.scm) ?: return null
        return highlightSpans(text, utf8.size, raw, data.names)
    }

    private fun langData(language: String): LangData? = cache.getOrPut(language) {
        val scm = runCatching { context.assets.open("scm/$language.scm").use { it.readBytes() } }.getOrNull()
            ?: return@getOrPut null
        val names = TreeSitterNative.nativeCaptureNames(language, scm) ?: return@getOrPut null
        LangData(scm, names)
    }

    companion object {
        /** Languages whose grammars ship in libxnotests. */
        val SUPPORTED = setOf(
            "asm", "bash", "c", "cpp", "css", "diff", "dockerfile", "go", "html", "java",
            "javascript", "json", "kotlin", "lua", "php", "python", "rust", "toml", "typescript",
            "xml", "yaml",
        )
    }
}
