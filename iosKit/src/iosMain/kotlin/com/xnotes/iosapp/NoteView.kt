package com.xnotes.iosapp

import com.xnotes.core.model.Rgba
import com.xnotes.platform.ios.IosPdfColorFilter
import platform.Foundation.NSUserDefaults

/** How pages are grouped into rows, as on Android: one a row, pairs, or a cover alone and then pairs. */
internal enum class ViewingMode(val label: String) {
    SINGLE("view_single"), DOUBLE("view_double"), COVER("view_cover");

    /** The page indices of each row of a [count]-page note. */
    fun rows(count: Int): List<IntRange> = when (this) {
        SINGLE -> (0 until count).map { it..it }
        DOUBLE -> (0 until count step 2).map { it..minOf(it + 1, count - 1) }
        COVER -> if (count == 0) emptyList() else listOf(0..0) + (1 until count step 2).map { it..minOf(it + 1, count - 1) }
    }
}

/**
 * How one note is shown. It belongs to this iPad, never to the note's file: each note keeps what was
 * changed for it, over defaults the reader can set for all notes.
 */
internal data class NoteView(
    val mode: ViewingMode = ViewingMode.SINGLE,
    val scrollbar: Boolean = false,
    val contrast: Int = 100,
    val invert: Int = 0,
    val brightness: Int = 100,
    val sepia: Int = 0,
    val multiply: Rgba = MULTIPLY_OFF,
    val screen: Rgba = SCREEN_OFF,
    val keepImages: Boolean = true,
    val verticalScroll: Boolean = true,
    val freeMovement: Boolean = false,
    /** Degrees clockwise the whole note is turned while it is read. */
    val rotation: Int = 0,
) {
    val pdfFilter get() = IosPdfColorFilter(contrast, invert, brightness, sepia, multiply, screen, keepImages)

    fun fields(): Map<String, String> = mapOf(
        "keepImages" to keepImages.toString(),
        "mode" to mode.name, "scrollbar" to scrollbar.toString(), "verticalScroll" to verticalScroll.toString(),
        "freeMovement" to freeMovement.toString(), "rotation" to "$rotation",
        "contrast" to "$contrast", "invert" to "$invert", "brightness" to "$brightness", "sepia" to "$sepia",
        "multiply" to "${multiply.r} ${multiply.g} ${multiply.b}", "screen" to "${screen.r} ${screen.g} ${screen.b}",
    )

    fun with(fields: Map<String, String>): NoteView {
        fun percent(key: String, now: Int, max: Int) = fields[key]?.toIntOrNull()?.coerceIn(0, max) ?: now
        fun color(key: String, now: Rgba) = fields[key]?.split(' ')?.mapNotNull { it.toIntOrNull()?.coerceIn(0, 255) }
            ?.takeIf { it.size == 3 }?.let { (r, g, b) -> Rgba(r, g, b) } ?: now
        return NoteView(
            keepImages = fields["keepImages"]?.toBooleanStrictOrNull() ?: keepImages,
            mode = ViewingMode.entries.firstOrNull { it.name == fields["mode"] } ?: mode,
            scrollbar = fields["scrollbar"]?.toBooleanStrictOrNull() ?: scrollbar,
            verticalScroll = fields["verticalScroll"]?.toBooleanStrictOrNull() ?: verticalScroll,
            freeMovement = fields["freeMovement"]?.toBooleanStrictOrNull() ?: freeMovement,
            rotation = fields["rotation"]?.toIntOrNull()?.takeIf { it in ROTATIONS } ?: rotation,
            contrast = percent("contrast", contrast, 200), invert = percent("invert", invert, 100),
            brightness = percent("brightness", brightness, 200), sepia = percent("sepia", sepia, 200),
            multiply = color("multiply", multiply), screen = color("screen", screen),
        )
    }

    companion object {
        /** White multiplies and black screens to nothing, so each is its blend's "off". */
        val MULTIPLY_OFF = Rgba(255, 255, 255)
        val SCREEN_OFF = Rgba(0, 0, 0)
        val ROTATIONS = listOf(0, 90, 180, 270)
    }
}

/** Keeps [NoteView]s in the app's own settings: the defaults, and each note's changes by its permanent id. */
internal class NoteViews(private val store: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
    private fun read(key: String): Map<String, String> = store.dictionaryForKey(key).orEmpty().entries
        .mapNotNull { (k, v) -> (k as? String)?.let { name -> (v as? String)?.let { name to it } } }.toMap()

    var defaults: NoteView
        get() = NoteView().with(read(DEFAULTS).ifEmpty { oldPreset() })
        set(value) = store.setObject(value.fields(), DEFAULTS)

    /** The one filter choice the iPad used to keep for every note. */
    private fun oldPreset(): Map<String, String> = when (store.stringForKey("note.pdfFilterPreset")) {
        "dark_invert" -> mapOf("invert" to "92", "contrast" to "105")
        "sepia_warm" -> mapOf("sepia" to "45", "brightness" to "98")
        else -> emptyMap()
    }

    fun load(document: String): NoteView =
        defaults.with(read(NOTE + document))

    /** Keep what [next] changes from [before], so everything untouched still follows the defaults. */
    fun save(document: String, before: NoteView, next: NoteView) {
        val was = before.fields()
        store.setObject(read(NOTE + document) + next.fields().filter { (k, v) -> was[k] != v }, NOTE + document)
    }

    fun reset(document: String) { store.removeObjectForKey(NOTE + document) }

    private companion object {
        const val DEFAULTS = "note.viewDefaults"
        const val NOTE = "note.view."
    }
}

internal val noteViews by lazy { NoteViews() }
