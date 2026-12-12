@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.model.*
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgTextMeasurer
import okio.Path
import platform.posix.link
import kotlin.native.ref.WeakReference

/** The clipboard and each paste own separate names for immutable files in the app sandbox. */
internal class PageClip private constructor(
    val cargo: PageCargo,
    val cut: Boolean,
    private val owner: WeakReference<Document>,
    private val dir: Path,
    val source: Path?,
    private val files: Map<Path, Path>,
) {
    fun isHome(doc: Document) = owner.get() === doc

    private var users = 1
    fun acquire() { users++ }
    fun release() {
        if (--users == 0) runCatching { KFiles.system.deleteRecursively(dir) }
    }

    /** Called only on detached, newly unpacked pages, never on the clipboard's own objects. */
    fun retain(pages: List<Page>, packages: Map<String, Path>, target: Path): Map<String, Path> {
        val saved = files.mapValues { (_, src) -> keep(src, target) }
        for (page in pages) for (item in page.items) when (item) {
            is ImageItem -> with(item.image) { item.image = ImageData(saved.getValue(file), width, height) }
            is AudioItem -> with(item.audio) { item.audio = AudioData(saved.getValue(file), ext, durationMs, peaks) }
            else -> Unit
        }
        return packages.mapValues { (_, file) -> saved.getValue(file) }
    }

    companion object {
        var current by mutableStateOf<PageClip?>(null)
            private set

        private fun keep(file: Path, dir: Path): Path {
            val copy = dir / "${Uuids.random()}.${file.name.substringAfterLast('.', "asset")}"
            check(link(file.toString(), copy.toString()) == 0)
            return copy
        }

        fun make(doc: Document, indices: List<Int>, cut: Boolean): PageClip {
            val cargo = PageCargo.pack(doc, indices, CgTextMeasurer)
            val dir = KFiles.tempDirectory() / "pages-${Uuids.random()}"
            KFiles.system.createDirectory(dir, mustCreate = true)
            try {
                val pdf = if (cargo.pdfIndices.isEmpty()) null else keep(checkNotNull(doc.pdfFile), dir)
                return PageClip(cargo, cut, WeakReference(doc), dir, pdf, cargo.files().associateWith { keep(it, dir) })
            } catch (failure: Throwable) {
                KFiles.system.deleteRecursively(dir)
                throw failure
            }
        }

        fun put(clip: PageClip?) {
            val old = current
            current = clip
            old?.release()
        }
    }
}
