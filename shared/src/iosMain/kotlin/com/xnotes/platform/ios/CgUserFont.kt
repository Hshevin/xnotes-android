@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.xnotes.platform.ios

import com.xnotes.core.pal.FontFace
import com.xnotes.core.pal.FontSpec
import kotlinx.cinterop.*
import platform.CoreFoundation.*
import platform.CoreGraphics.*
import platform.CoreText.*
import platform.Foundation.*
import platform.UIKit.*
import kotlin.math.abs
import kotlin.native.ref.createCleaner

/** Holds the actual file's face even when Core Text has already registered its PostScript name. */
class CgUserFont private constructor(private val font: CGFontRef) {
    private val cleaner = createCleaner(font) { CGFontRelease(it) }
    private var registered = false
    private val traits = sized(100.0).fontDescriptor.symbolicTraits

    val mono: Boolean = memScoped {
        val face = checkNotNull(CTFontCreateWithGraphicsFont(font, 100.0, null, null))
        try {
            val glyph = alloc<CGGlyphVar>()
            val code = alloc<UShortVar>()
            val widths = "ilWM. ".map { c ->
                code.value = c.code.toUShort()
                CTFontGetGlyphsForCharacters(face, code.ptr, glyph.ptr, 1)
                CTFontGetAdvancesForGlyphs(face, kCTFontOrientationHorizontal, glyph.ptr, null, 1)
            }
            widths.all { abs(it - widths.first()) < 0.5 }
        } finally { CFRelease(face) }
    }

    private fun sized(size: Double, slant: Boolean = false): UIFont = memScoped {
        val matrix = if (slant) CGAffineTransformMake(1.0, 0.0, 0.22, 1.0, 0.0, 0.0).getPointer(this) else null
        CFBridgingRelease(CTFontCreateWithGraphicsFont(font, size, matrix, null)) as UIFont
    }

    internal class Resolved(val face: UIFont, val fakeBold: Boolean)

    companion object {
        private val lock = NSLock()
        private val families = mutableMapOf<FontFace, CgUserFont>()
        private val cache = mutableMapOf<FontSpec, Resolved>()

        fun read(bytes: ByteArray): CgUserFont? {
            if (bytes.isEmpty()) return null
            val data = bytes.usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), bytes.size.toLong()) } ?: return null
            val provider = try { CGDataProviderCreateWithCFData(data) } finally { CFRelease(data) } ?: return null
            val font = try { CGFontCreateWithDataProvider(provider) } finally { CGDataProviderRelease(provider) }
            return font?.let(::CgUserFont)
        }

        /** Registration is best effort: a system face with the same name cannot be unregistered. */
        fun replace(face: FontFace, next: CgUserFont?) {
            lock.lock()
            try {
                val previous = families.remove(face)
                if (previous?.registered == true) CTFontManagerUnregisterGraphicsFont(previous.font, null)
                if (next != null) {
                    next.registered = CTFontManagerRegisterGraphicsFont(next.font, null)
                    families[face] = next
                }
                cache.clear()
            } finally { lock.unlock() }
        }

        internal fun resolve(spec: FontSpec, size: Double): Resolved? {
            lock.lock()
            try {
                val custom = families[spec.face] ?: return null
                if (cache.size >= 256) cache.clear()
                return cache.getOrPut(spec) {
                    val slant = spec.italic && custom.traits and UIFontDescriptorTraitItalic == 0u
                    val bold = spec.bold && custom.traits and UIFontDescriptorTraitBold == 0u
                    Resolved(custom.sized(size, slant), bold)
                }
            } finally { lock.unlock() }
        }
    }
}
