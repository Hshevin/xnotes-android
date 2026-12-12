package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.pal.FontFace
import com.xnotes.core.pal.FontFamilyName
import com.xnotes.kio.KFiles
import com.xnotes.kio.atomicWrite
import com.xnotes.platform.ios.CgUserFont
import com.xnotes.storage.ios.IosStorageLocations
import okio.Path

internal object UserFonts {
    class Font(val face: FontFace, val mono: Boolean)
    enum class Problem { UNNAMED, BUILT_IN, UNREADABLE }
    sealed interface Result {
        class Added(val font: Font) : Result
        class Refused(val problem: Problem, val name: String = "") : Result
    }

    val store by lazy { UserFontStore(IosStorageLocations.`private` / "fonts") }
    val all: List<Font> get() = store.all
    fun install() = store.install()
    fun import(bytes: ByteArray, sourceName: String?): Result = store.import(bytes, sourceName)
    fun remove(face: FontFace) = store.remove(face)
}

private val builtIn = setOf("sans", "serif", "mono", "hand", "default")

/** Checks the file without publishing a face or changing the font directory. */
internal class FontImport(val bytes: ByteArray, sourceName: String?) {
    val name = FontFamilyName.sanitize(FontFamilyName.parse(bytes) ?: sourceName?.substringBeforeLast('.')).orEmpty()
    val loaded = if (name.isEmpty() || name.lowercase() in builtIn) null else CgUserFont.read(bytes)
    val problem = when {
        name.isEmpty() -> UserFonts.Problem.UNNAMED
        name.lowercase() in builtIn -> UserFonts.Problem.BUILT_IN
        loaded == null -> UserFonts.Problem.UNREADABLE
        else -> null
    }
}

/** One file per family. Its name carries the same mono marker Android uses across launches. */
internal class UserFontStore(private val directory: Path) {
    private val fs = KFiles.system
    var all by mutableStateOf(emptyList<UserFonts.Font>())
        private set

    private fun file(font: UserFonts.Font) = directory / (font.face.id + if (font.mono) ".mono.ttf" else ".ttf")
    fun files(): List<Path> = all.map(::file)

    fun install() {
        val found = mutableMapOf<FontFace, UserFonts.Font>()
        for (path in fs.listOrNull(directory).orEmpty()) {
            if (!path.name.endsWith(".ttf") || fs.metadataOrNull(path)?.isRegularFile != true) continue
            val name = path.name.removeSuffix(".ttf").removeSuffix(".mono")
            if (name.lowercase() in builtIn || FontFamilyName.sanitize(name) != name) continue
            val loaded = runCatching { CgUserFont.read(fs.read(path) { readByteArray() }) }.getOrNull() ?: continue
            val face = FontFace(name)
            CgUserFont.replace(face, loaded)
            found[face] = UserFonts.Font(face, path.name.endsWith(".mono.ttf"))
        }
        for (old in all) if (old.face !in found) CgUserFont.replace(old.face, null)
        all = found.values.sortedBy { it.face.id.lowercase() }
    }

    fun import(bytes: ByteArray, sourceName: String?): UserFonts.Result = import(FontImport(bytes, sourceName))

    fun import(input: FontImport): UserFonts.Result {
        val name = input.name
        val loaded = input.loaded ?: return UserFonts.Result.Refused(checkNotNull(input.problem), name)
        val font = UserFonts.Font(FontFace(name), loaded.mono)
        val old = all.firstOrNull { it.face == font.face }
        try {
            fs.createDirectories(directory)
            atomicWrite(fs, file(font)) { it.write(input.bytes) }
            if (old != null && old.mono != font.mono) fs.delete(file(old))
        } catch (_: okio.IOException) {
            return UserFonts.Result.Refused(UserFonts.Problem.UNREADABLE, name)
        }
        CgUserFont.replace(font.face, loaded)
        all = (all.filterNot { it.face == font.face } + font).sortedBy { it.face.id.lowercase() }
        return UserFonts.Result.Added(font)
    }

    fun remove(face: FontFace) {
        val font = all.firstOrNull { it.face == face } ?: return
        fs.delete(file(font))
        CgUserFont.replace(face, null)
        all = all - font
    }
}
