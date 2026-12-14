package com.xnotes.iosapp.home

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Document
import com.xnotes.core.pal.NightInk
import com.xnotes.core.text.HighlightTheme
import com.xnotes.iosapp.AppPreferences
import com.xnotes.iosapp.CodeColors
import com.xnotes.iosapp.PageImages
import com.xnotes.iosapp.PanelMapScene
import com.xnotes.iosapp.bitmap
import com.xnotes.iosapp.noteViews
import com.xnotes.iosapp.black
import com.xnotes.iosapp.Workspaces
import com.xnotes.iosapp.white
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.storage.ios.IosDocumentEntry
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** What a tile shows of a document once it has been read: its first page or drawing, how many pages, and whether it marks up a PDF. */
internal class DocPreview(val image: ImageBitmap?, val pages: Int, val pdf: Boolean)

internal fun Document.thumbnailImages(dark: Boolean, codeDark: Boolean = dark): PageImages {
    val filter = noteViews.load(identity.documentId).pdfFilter
    return PageImages(this, dark, filterProvider = { filter }, thumbnail = true, code = CodeColors.provider(codeDark))
}

/** First-page previews for the home tiles, read one document at a time and kept for as long as the file is unchanged. */
internal object HomeThumbs {
    /** Long side of a rendered preview, in pixels: a medium tile at 2x with room to spare. */
    private const val EDGE = 480
    private const val CANVAS_H = 340
    data class Appearance(val dark: Boolean, val theme: HighlightTheme?, val filters: Int, val reload: Int)
    private class Cached(val appearance: Appearance, val preview: DocPreview)
    private val previews = mutableStateMapOf<String, Cached>()
    // PDFium and the document reader are not shared between threads; one reader keeps them serial.
    internal val reader = Mutex()

    private var filters by mutableIntStateOf(0)

    /** A note's PDF filter changed, which its file knows nothing of. */
    fun refilter() { filters++; previews.clear() }

    fun appearance(dark: Boolean) = Appearance(dark, CodeColors.active(dark), filters, AppPreferences.reloadRevision)

    private fun key(entry: IosDocumentEntry, dark: Boolean) = "${Workspaces.current.id}|${entry.placeholder}|${entry.path}|${entry.modifiedAtMillis}|$dark"

    fun cached(entry: IosDocumentEntry, dark: Boolean): DocPreview? {
        val cached = previews[key(entry, dark)] ?: return null
        return cached.preview.takeIf { cached.appearance == appearance(dark) }
    }

    suspend fun load(entry: IosDocumentEntry, dark: Boolean): DocPreview {
        if (entry.placeholder) return DocPreview(null, 0, false)
        val style = appearance(dark)
        val files = Workspaces.files
        cached(entry, dark)?.let { return it }
        val made = reader.withLock {
            cached(entry, dark) ?: withContext(Dispatchers.Default) { render(entry, dark, files.store) }
        }
        if (Workspaces.files === files && style == appearance(dark)) previews[key(entry, dark)] = Cached(style, made)
        return made
    }

    private fun render(entry: IosDocumentEntry, dark: Boolean, store: LiteStore): DocPreview {
        val opened = store.open(entry.path) as? LiteOpen.Opened ?: return DocPreview(null, 0, false)
        return opened.session.use { session ->
            runCatching {
                session.note?.let { doc ->
                    doc.thumbnailImages(dark).use { images -> DocPreview(images.page(0, EDGE).bitmap(), doc.pages.size, doc.pdfFile != null) }
                } ?: session.canvas?.let { canvas ->
                    val paper = canvas.background.paperColor ?: if (dark) black else white
                    val night = NightInk.enabled(dark, paper)
                    val mapItems = PanelMapScene(wantsMeshes = false)
                        .update(canvas.map.state, canvas.map.collapsed, canvas.layers.entries.map { it.id }, night)
                    val items = canvas.layers.stacked(canvas.items + mapItems).filter { canvas.layers.visible(it) }
                    val bounds = items.map { it.paintBounds() }.reduceOrNull(Rect::union)
                    val surface = CgSurfaceFactory.create(EDGE, CANVAS_H)
                    try {
                        surface.fill(paper)
                        if (bounds != null && bounds.w > 0 && bounds.h > 0) {
                            val renderer = surface.renderer(nightInk = night)
                            val pad = EDGE * 0.06
                            val scale = minOf((EDGE - 2 * pad) / bounds.w, (CANVAS_H - 2 * pad) / bounds.h)
                            renderer.translate(
                                ((EDGE - bounds.w * scale) / 2).roundToInt().toDouble(),
                                ((CANVAS_H - bounds.h * scale) / 2).roundToInt().toDouble(),
                            )
                            renderer.scale(scale, scale)
                            renderer.translate(-bounds.x, -bounds.y)
                            items.forEach { it.paint(renderer) }
                        }
                        DocPreview(surface.image().bitmap(), 0, false)
                    } finally { surface.recycle() }
                }
            }.getOrNull() ?: DocPreview(null, 0, false)
        }
    }
}
