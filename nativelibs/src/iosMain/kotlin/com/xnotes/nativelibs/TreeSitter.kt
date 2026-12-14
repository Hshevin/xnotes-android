@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.nativelibs

import com.xnotes.nativelibs.interop.*
import kotlinx.cinterop.*

object TreeSitter {
    private val indices = (0 until xn_ts_count()).associateBy { checkNotNull(xn_ts_name(it)).toKString() }

    fun languages(): Set<String> = indices.keys.toSet()

    fun parseSExpression(language: String, source: String): String? {
        val index = indices[language] ?: return null
        val bytes = source.encodeToByteArray()
        val expression = bytes.usePinned {
            xn_ts_parse(index, if (bytes.isEmpty()) null else it.addressOf(0), bytes.size)
        } ?: return null
        return try {
            expression.toKString()
        } finally {
            xn_ts_free(expression)
        }
    }

    /** Flat start byte, exclusive end byte, capture index triples, in query order. */
    fun highlight(language: String, utf8: ByteArray, scm: ByteArray): IntArray? {
        val index = indices[language] ?: return null
        return memScoped {
            val count = alloc<IntVar>()
            val data = utf8.usePinned { text ->
                scm.usePinned { query ->
                    xn_ts_highlight(index, if (utf8.isEmpty()) null else text.addressOf(0), utf8.size,
                        if (scm.isEmpty()) null else query.addressOf(0), scm.size, count.ptr)
                }
            } ?: return null
            try {
                IntArray(count.value) { data[it] }
            } finally {
                xn_ts_free(data)
            }
        }
    }

    fun captureNames(language: String, scm: ByteArray): Array<String>? {
        val index = indices[language] ?: return null
        val names = mutableListOf<String>()
        val ref = StableRef.create(names)
        try {
            val ok = scm.usePinned {
                xn_ts_capture_names(index, if (scm.isEmpty()) null else it.addressOf(0), scm.size, ref.asCPointer(),
                    staticCFunction { context, name, length ->
                        context!!.asStableRef<MutableList<String>>().get().add(name!!.readBytes(length).decodeToString())
                        Unit
                    })
            }
            return if (ok) names.toTypedArray() else null
        } finally {
            ref.dispose()
        }
    }
}
