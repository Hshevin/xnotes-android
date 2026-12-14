@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp.home

import androidx.compose.ui.graphics.ImageBitmap
import com.xnotes.iosapp.bitmap
import com.xnotes.iosapp.store
import com.xnotes.platform.ios.paperRect
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import okio.Path
import kotlin.math.roundToInt

internal object PageStrip {
    /** Render up to [max] pages on light paper at a fixed height. Call on a worker. */
    suspend fun load(path: Path, max: Int, heightPx: Int, dark: Boolean = false): List<ImageBitmap> {
        if (max <= 0 || heightPx <= 0) return emptyList()
        val work = currentCoroutineContext()
        return HomeThumbs.reader.withLock {
            work.ensureActive()
            try {
                store.NoteSources(listOf(path)) { work.ensureActive() }.use { sources ->
                    val doc = sources.read(::originalPdf).single()
                    doc.thumbnailImages(dark = false, codeDark = dark).use { images ->
                        List(minOf(max, doc.pages.size)) { i ->
                            work.ensureActive()
                            autoreleasepool {
                                val paper = doc.pages[i].paperRect(doc)
                                val edge = maxOf(heightPx, (heightPx * paper.w / paper.h).roundToInt())
                                images.page(i, edge).bitmap()
                            }
                        }.also { work.ensureActive() }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
