@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.nativelibs

import com.xnotes.nativelibs.interop.xnotes_convert
import platform.posix.*

/** Render to a fresh, private file. Never truncate a pre-existing destination. */
object Docx {
    fun convert(source: String, destination: String): Boolean {
        val input = open(source, O_RDONLY or O_NOFOLLOW)
        if (input < 0) return false
        val output = open(destination, O_WRONLY or O_CREAT or O_EXCL, 0x180)
        if (output < 0) {
            close(input)
            return false
        }
        // Both file descriptors now belong to Rust, even if rendering fails.
        if (xnotes_convert(input, output)) return true
        unlink(destination)
        return false
    }
}
