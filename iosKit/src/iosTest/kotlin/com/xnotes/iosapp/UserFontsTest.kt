package com.xnotes.iosapp

import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.FontFace
import com.xnotes.core.pal.FontSpec
import com.xnotes.core.pal.TextFlags
import com.xnotes.format.SettingsArchive
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.platform.ios.CgUserFont
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.IOException
import okio.Path.Companion.toPath
import platform.Foundation.NSBundle
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIFont
import kotlin.test.*

internal fun importFixture(name: String) = KFiles.system.read(
    checkNotNull(NSBundle.mainBundle.pathForResource("imports", ofType = null)).toPath() / name,
) { readByteArray() }

class UserFontsTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val fonts = UserFontStore(root / "fonts")
    private val face = FontFace("IBM Plex Mono")
    private val spec = FontSpec(24.0, face)
    private fun width() = CgTextMeasurer.advances("iiiiiiWW", spec).sum()
    private fun outline(font: FontSpec = spec) = CgTextMeasurer.outline("WM", font, 400.0, TextFlags()).map { contour ->
        contour.start to contour.segments.map { it.end }
    }

    @AfterTest fun cleanup() {
        for (font in fonts.all) CgUserFont.replace(font.face, null)
        CgUserFont.replace(face, null)
        fs.deleteRecursively(root)
    }

    @Test fun familyResolvesTheFileAcrossReplacementRelaunchAndRemoval() {
        val system = width()
        val regular = importFixture("regular.ttf")
        val first = assertIs<UserFonts.Result.Added>(fonts.import(regular, "ignored.otf")).font
        assertEquals(face, first.face)
        assertTrue(first.mono)
        assertEquals("IBMPlexMono-Regular", UIFont.fontWithName("IBMPlexMono-Regular", 12.0)?.fontName)
        assertEquals(listOf(root / "fonts" / "IBM Plex Mono.mono.ttf"), fonts.files())
        val imported = width()
        assertNotEquals(system, imported)
        val shape = outline()
        assertTrue(shape.isNotEmpty())
        assertIs<UserFonts.Result.Added>(fonts.import(importFixture("bold.ttf"), null))
        assertEquals(1, fonts.all.size)
        val bold = outline()
        assertNotEquals(shape, bold)
        CgUserFont.replace(face, null)
        assertEquals(system, width())
        val next = UserFontStore(root / "fonts")
        next.install()
        assertEquals(face, next.all.single().face)
        assertEquals(bold, outline())
        next.remove(face)
        assertTrue(next.all.isEmpty())
        assertTrue(fs.list(root / "fonts").isEmpty())
        assertEquals(system, width())
    }

    @Test fun aRegularFileAlsoDrawsBoldItalicAndBothTogether() {
        assertIs<UserFonts.Result.Added>(fonts.import(importFixture("regular.ttf"), null))
        fun pixels(font: FontSpec): ByteArray {
            val surface = CgSurfaceFactory.create(256, 100, 1.0)
            return try {
                surface.fill(Rgba(255, 255, 255))
                surface.renderer().drawTextRun("IIII", 30.0, 70.0, font, Rgba(0, 0, 0))
                surface.premultipliedRgba()
            } finally { surface.recycle() }
        }
        fun ink(bytes: ByteArray) = bytes.sumOf { 255 - (it.toInt() and 255) }
        val plain = pixels(spec)
        val bold = pixels(spec.copy(bold = true))
        val italic = pixels(spec.copy(italic = true))
        val both = pixels(spec.copy(italic = true, bold = true))
        assertNotEquals(outline(), outline(spec.copy(bold = true)))
        assertNotEquals(outline(), outline(spec.copy(italic = true)))
        assertTrue(ink(plain) > 0)
        assertTrue(ink(bold) > ink(plain))
        assertFalse(plain.contentEquals(italic))
        assertFalse(bold.contentEquals(both))
        assertTrue(ink(both) > ink(italic))
    }

    @Test fun theInstalledFileTakesPriorityOverAResolvableSystemFamily() {
        val georgia = FontFace("Georgia")
        fun sample() = CgTextMeasurer.advances("iiiiiWW", spec.copy(face = georgia)).toList()
        val system = sample()
        fs.createDirectories(root / "fonts")
        fs.write(root / "fonts" / "Georgia.mono.ttf") { write(importFixture("regular.ttf")) }
        fonts.install()
        assertNotEquals(system, sample())
        assertEquals(sample().first(), sample().last(), 0.01)
        fonts.remove(georgia)
        assertEquals(system, sample())
    }

    @Test fun refusedFontsLeaveTheOldFileIntact() {
        val file = importFixture("LiberationSerif-Regular.ttf")
        val added = assertIs<UserFonts.Result.Added>(fonts.import(file, null))
        assertFalse(added.font.mono)
        assertEquals("Liberation Serif.ttf", fonts.files().single().name)
        val bad = byteArrayOf(1, 2, 3)
        fun problem(name: String?) = assertIs<UserFonts.Result.Refused>(fonts.import(bad, name)).problem
        assertEquals(UserFonts.Problem.UNNAMED, problem(null))
        for (id in listOf("Sans", "serif", "mono", "hand", "DEFAULT")) assertEquals(UserFonts.Problem.BUILT_IN, problem("$id.ttf"))
        assertEquals(UserFonts.Problem.UNREADABLE, problem("Liberation Serif.ttf"))
        assertContentEquals(file, fs.read(fonts.files().single()) { readByteArray() })
    }

    @Test fun aCollectionUsesTheFirstFaceAndReplacesTheOldMonoMarker() {
        val bytes = importFixture("regular.ttf")
        // TTC table offsets are absolute, including the collection header.
        fun get(offset: Int) = bytes[offset].toInt() and 255
        val count = get(4) * 256 + get(5)
        for (i in 0 until count) {
            val offset = 20 + i * 16
            val start = Buffer().write(bytes, offset, 4).readInt()
            Buffer().writeInt(start + 16).readByteArray().copyInto(bytes, offset)
        }
        val collection = Buffer().writeUtf8("ttcf").writeInt(65536).writeInt(1).writeInt(16).write(bytes).readByteArray()
        val old = root / "fonts" / "IBM Plex Mono.ttf"
        fs.createDirectories(root / "fonts")
        fs.write(old) { write(importFixture("LiberationSerif-Regular.ttf")) }
        fonts.install()
        assertFalse(fonts.all.single().mono)
        val added = assertIs<UserFonts.Result.Added>(fonts.import(collection, "collection.ttc"))
        assertEquals(face, added.font.face)
        assertTrue(added.font.mono)
        assertFalse(fs.exists(old))
        assertContentEquals(collection, fs.read(fonts.files().single()) { readByteArray() })
        assertIs<UserFonts.Result.Added>(fonts.import(importFixture("LiberationSerif-Regular.ttf"), "renamed.ttf"))
        assertEquals(listOf("IBM Plex Mono", "Liberation Serif"), fonts.all.map { it.face.id })
    }

    @Test fun backupWaitsForConfirmationToInstallItsFont() = runBlocking {
        val bytes = importFixture("regular.ttf")
        val system = width()
        assertIs<UserFonts.Result.Added>(fonts.import(bytes, null))
        val suite = Uuids.random()
        val defaults = NSUserDefaults(suiteName = suite)
        try {
            val transfer = SettingsTransfer(defaults, fonts)
            val file = root / "settings.zip"
            IosPreferencesState(defaults).appearance = "dark"
            withContext(Dispatchers.Default) { transfer.export(file) }
            IosPreferencesState(defaults).appearance = "light"
            fonts.remove(face)
            SettingsArchive.read(file) { name, data ->
                assertEquals("IBM Plex Mono.mono.ttf", name)
                assertContentEquals(bytes, data)
            }
            val backup = withContext(Dispatchers.Default) { assertNotNull(transfer.read(file)) }
            val blocked = root / "blocked"
            fs.write(blocked) { writeUtf8("not a directory") }
            assertFailsWith<IOException> { SettingsTransfer(defaults, UserFontStore(blocked)).apply(backup) }
            assertEquals("light", IosPreferencesState(defaults).appearance)
            assertTrue(fonts.all.isEmpty())
            assertEquals(system, width())
            transfer.apply(backup)
            assertEquals("dark", IosPreferencesState(defaults).appearance)
            assertEquals(face, fonts.all.single().face)
            assertNotEquals(system, width())
        } finally { defaults.removePersistentDomainForName(suite) }
    }
}
