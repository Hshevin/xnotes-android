@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.audio.InkFade
import com.xnotes.core.audio.RecordingIds
import com.xnotes.core.audio.SyncIndex
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.AddItem
import com.xnotes.core.history.RenameAudio
import com.xnotes.core.history.UnlinkSync
import com.xnotes.core.infinite.AddCanvasItem
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.OnCanvas
import com.xnotes.core.model.*
import com.xnotes.canvas.Selected
import com.xnotes.iosapp.audio.AudioFiles
import com.xnotes.iosapp.audio.AudioOwner
import com.xnotes.iosapp.audio.Playback
import com.xnotes.iosapp.audio.RecordOwner
import com.xnotes.iosapp.audio.Recording
import com.xnotes.iosapp.audio.RecordingMessage
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgTextMeasurer
import okio.Path
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSURL
import platform.Foundation.currentLocale
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString

/**
 * Bridges an [InkEditor] (paged note or infinite canvas) to [Recording] and [Playback]:
 * places pills, stamps newly created ink while recording, fades future ink during playback,
 * scrolls to follow ink, and handles taps on pills and synced ink.
 */
internal class EditorAudio(private val editor: InkEditor) : RecordOwner, AudioOwner {
    var fade: InkFade? = null
        private set
    var recoveryOpen by mutableStateOf(false)
    var visiblePageCenter: ((Int) -> Pt?)? = null
    var followPageItem: ((Int, CanvasItem) -> Unit)? = null
    var followCanvasItem: ((CanvasItem) -> Unit)? = null
    var onCanvasItemChanged: ((CanvasItem) -> Unit)? = null

    private var pageSyncIndex: SyncIndex<Page>? = null
    private var pageSyncRev = -1
    private var canvasSyncIndex: SyncIndex<Unit>? = null
    private var canvasSyncRev = -1

    override val documentId: String
        get() = editor.session.note?.identity?.documentId
            ?: editor.session.canvas?.identity?.documentId
            ?: editor.session.documentId

    override val recordingDir: Path
        get() = editor.session.pageAssets / "audio"

    fun defaultRecordingName(): String = runCatching {
        val formatter = NSDateFormatter()
        formatter.locale = NSLocale.currentLocale
        formatter.setLocalizedDateFormatFromTemplate("dMMMjjmm")
        formatter.stringFromDate(NSDate()).ifBlank { text("recording") }
    }.getOrDefault(text("recording"))

    fun startRecording() {
        if (editor.effectiveReadOnly) return
        Recording.start(this, defaultRecordingName())
    }

    override fun freshRecordingId(): Int = RecordingIds.next(allItems())

    private fun allItems(): List<CanvasItem> =
        editor.session.note?.pages?.flatMap { it.items }
            ?: editor.session.canvas?.items
            ?: emptyList()

    fun currentRids(): Set<Int> = allItems().filterIsInstance<AudioItem>().mapTo(hashSetOf()) { it.rid }

    fun stamp(items: List<CanvasItem>) {
        if (items.isNotEmpty()) Recording.stamp(this, items)
    }

    fun stamp(item: CanvasItem) = Recording.stamp(this, listOf(item))

    override fun placeRecording(audio: AudioData, name: String, rid: Int): AudioItem? {
        if (editor.readOnly) return null
        val note = editor.session.note
        val canvas = editor.session.canvas
        return when {
            note != null -> {
                val page = editor.panels.page?.takeIf { it in note.pages } ?: note.pages.firstOrNull() ?: return null
                val index = note.pages.indexOf(page)
                val center = visiblePageCenter?.invoke(index) ?: Pt(page.width / 2.0, page.height / 2.0)
                val raw = AudioItem.boxAt(center, note.dpi)
                val x = raw.x.coerceIn(0.0, (page.width - raw.w).coerceAtLeast(0.0))
                val y = raw.y.coerceIn(0.0, (page.height - raw.h).coerceAtLeast(0.0))
                val item = AudioItem(audio, Rect(x, y, raw.w, raw.h), name, rid, CgTextMeasurer)
                adoptUnlocked(page.layers, item)
                if (!editor.editPanel { AddItem(page, item).also { it.redo() } }) return null
                editor.selection?.select(listOf(Selected(index, item)))
                item
            }
            canvas != null -> {
                val center = editor.visibleCanvas?.center ?: editor.liveCanvasView?.let { vp ->
                    Pt(vp.originX + 260.0 / vp.scale.coerceAtLeast(0.1), vp.originY + 220.0 / vp.scale.coerceAtLeast(0.1))
                } ?: Pt.ZERO
                val item = AudioItem(audio, AudioItem.boxAt(center, 150), name, rid, CgTextMeasurer)
                adoptUnlocked(canvas.layers, item)
                if (!editor.editPanel { AddCanvasItem(canvas, item).also { it.redo() } }) return null
                editor.selection?.select(listOf(Selected(0, item)))
                item
            }
            else -> null
        }
    }

    private fun adoptUnlocked(layers: DrawingLayers, item: CanvasItem) {
        if (layers.writable) {
            layers.adopt(item)
        } else {
            val fallback = layers.entries.firstOrNull { !it.locked && it.visible }?.id
                ?: layers.entries.firstOrNull { !it.locked }?.id
                ?: DrawingLayers.DEFAULT
            item.layerId = if (fallback == DrawingLayers.DEFAULT) null else fallback
        }
    }

    /** Attach a user-picked audio file, place it, and decode its waveform off the main thread. */
    fun placeAttached(audio: AudioData, title: String) {
        val item = placeRecording(audio, title.ifBlank { text("recording") }, freshRecordingId())
        if (item == null) {
            runCatching { KFiles.system.delete(audio.file) }
            editor.showNotice(text("err_audio_unplayable"))
            return
        }
        val expectedFile = audio.file
        AudioFiles.peaks(audio) { peaks ->
            if (holdsAudio(item) && item.audio.file == expectedFile && item.audio.peaks.isEmpty()) {
                recordingMoved(item, item.audio.withPeaks(peaks ?: ByteArray(AudioData.PEAK_BINS) { 40 }))
            }
        }
    }

    override fun recordingMoved(item: AudioItem, audio: AudioData) {
        if (!holdsAudio(item)) return
        item.audio = audio
        editor.markAudioUpdated()
        audioRepaint(item)
    }

    override fun recordingMessage(message: RecordingMessage) {
        when (message) {
            RecordingMessage.NO_PERMISSION -> editor.showNotice(
                text("err_mic_needed"),
                text("mic_settings") to { openAppSettings() },
            )
            RecordingMessage.FAILED -> editor.showNotice(text("err_record_failed"))
            RecordingMessage.LOW_STORAGE -> editor.showNotice(text("err_storage_low"))
            RecordingMessage.DISCARDED -> editor.showNotice(
                text("recording_discarded"),
                text("undo") to { Recording.restoreDiscarded() },
                durationMs = 15_000L,
            )
        }
    }

    override fun holdsAudio(item: AudioItem): Boolean =
        editor.session.note?.pages?.any { p -> p.items.any { it === item } }
            ?: editor.session.canvas?.items?.any { it === item }
            ?: false

    override fun audioPositionKey(rid: Int): String? = documentId.takeIf { it.isNotEmpty() }?.let { "$it#$rid" }

    override fun audioFailed() {
        editor.showNotice(text("err_audio_unplayable"))
    }

    override fun audioBusy() {
        editor.showNotice(text("audio_off_while_recording"))
    }

    override fun audioRepaint(item: AudioItem) {
        val note = editor.session.note
        if (note != null) {
            val index = note.pages.indexOfFirst { p -> p.items.any { it === item } }
            if (index >= 0) editor.invalidatePage?.invoke(index) ?: editor.invalidate?.invoke()
            return
        }
        onCanvasItemChanged?.invoke(item) ?: editor.invalidate?.invoke()
    }

    private fun pageSyncFor(rid: Int, doc: Document): SyncIndex<Page> {
        pageSyncIndex?.takeIf { it.rid == rid && pageSyncRev == editor.revision }?.let { return it }
        val items = doc.pages.flatMap { p -> p.items.filter { it.sync?.rid == rid }.map { p to it } }
        return SyncIndex(rid, items).also {
            pageSyncIndex = it
            pageSyncRev = editor.revision
        }
    }

    private fun canvasSyncFor(rid: Int, doc: InfiniteDocument): SyncIndex<Unit> {
        canvasSyncIndex?.takeIf { it.rid == rid && canvasSyncRev == editor.revision }?.let { return it }
        val items = doc.items.filter { it.sync?.rid == rid }.map { Unit to it }
        return SyncIndex(rid, items).also {
            canvasSyncIndex = it
            canvasSyncRev = editor.revision
        }
    }

    override fun audioPlayhead(rid: Int?, from: Int, to: Int) {
        val prev = fade
        val next = rid?.let { InkFade(it, to) }
        fade = next
        if (prev == null && next == null) return
        val note = editor.session.note
        if (note != null) {
            if (prev == null || next == null || prev.rid != next.rid) {
                for ((i, page) in note.pages.withIndex()) {
                    if (page.items.any { prev?.fades(it) == true || next?.fades(it) == true }) {
                        editor.invalidatePage?.invoke(i)
                    }
                }
                return
            }
            if (from == to) return
            val crossed = pageSyncFor(next.rid, note).between(minOf(from, to), maxOf(from, to))
            if (crossed.isEmpty()) return
            val pages = crossed.mapNotNull { note.pages.indexOf(it.place).takeIf { idx -> idx >= 0 } }.toSet()
            for (idx in pages) editor.invalidatePage?.invoke(idx)
            if (to > from && Playback.follow && Playback.session?.playing == true) {
                val last = crossed.last()
                val idx = note.pages.indexOf(last.place)
                if (idx >= 0) followPageItem?.invoke(idx, last.item)
            }
            return
        }
        val canvas = editor.session.canvas ?: return
        if (prev != null && next != null && prev.rid == next.rid) {
            val crossed = canvasSyncFor(next.rid, canvas).between(minOf(from, to), maxOf(from, to))
            if (crossed.isEmpty()) return
            if (to > from && Playback.follow && Playback.session?.playing == true) {
                followCanvasItem?.invoke(crossed.last().item)
            }
        }
        editor.invalidate?.invoke()
    }

    fun tapPage(pageIndex: Int, local: Pt, zoom: Double): Boolean {
        val page = editor.session.note?.pages?.getOrNull(pageIndex) ?: return false
        val visible = page.visibleItems
        val item = visible.lastOrNull { it is AudioItem && it.contains(local) } as? AudioItem
        if (item != null) {
            Playback.tap(this, item, local)
            return true
        }
        val s = Playback.session?.takeIf { it.owner === this } ?: return false
        val reach = INK_TAP_PT / zoom.coerceAtLeast(0.05)
        val ink = visible.lastOrNull { it.sync?.rid == s.item.rid && (it.contains(local) || it.intersectsCircle(local.x, local.y, reach)) }
            ?: return false
        Playback.playFromMoment(ink.sync!!.ms)
        return true
    }

    fun tapCanvas(at: Pt, zoom: Double): Boolean {
        val canvas = editor.session.canvas ?: return false
        val reach = INK_TAP_PT / zoom.coerceAtLeast(0.05)
        val near = canvas.itemsIn(Rect(at.x - reach, at.y - reach, 2 * reach, 2 * reach)).filter(canvas.layers::visible)
        val item = near.lastOrNull { it is AudioItem && it.contains(at) } as? AudioItem
        if (item != null) {
            Playback.tap(this, item, at)
            return true
        }
        val s = Playback.session?.takeIf { it.owner === this } ?: return false
        val ink = near.lastOrNull { it.sync?.rid == s.item.rid && (it.contains(at) || it.intersectsCircle(at.x, at.y, reach)) }
            ?: return false
        Playback.playFromMoment(ink.sync!!.ms)
        return true
    }

    fun playOrToggle(item: AudioItem) {
        val s = Playback.session
        if (s != null && s.owner === this && s.item === item) Playback.toggle()
        else Playback.open(this, item)
    }

    fun rename(item: AudioItem, nextName: String) {
        val clean = nextName.trim()
        if (clean.isEmpty() || clean == item.name) return
        val cmd = RenameAudio(item, item.name, clean)
        val wrapped = editor.session.canvas?.let { OnCanvas(it, cmd, listOf(item)) } ?: cmd
        editor.editPanel { wrapped.also { it.redo() } }
        audioRepaint(item)
    }

    fun unlinkInk(item: AudioItem) {
        val marks = allItems().mapNotNull { candidate ->
            candidate.sync?.takeIf { it.rid == item.rid }?.let { candidate to it }
        }
        if (marks.isEmpty()) {
            editor.showNotice(text("audio_nothing_linked"))
            return
        }
        val cmd = UnlinkSync(marks)
        val wrapped = editor.session.canvas?.let { OnCanvas(it, cmd, marks.map { it.first }) } ?: cmd
        if (editor.editPanel { wrapped.also { it.redo() } }) {
            editor.showNotice(text("audio_unlinked"), text("undo") to { editor.replay(true) }, durationMs = 8_000L)
        }
    }

    /** Copy an audio item's file to a clean temp name for sharing or saving via Files. */
    fun exportFile(item: AudioItem): Path? = runCatching {
        val dir = KFiles.tempDirectory() / "audio-export"
        KFiles.system.deleteRecursively(dir)
        KFiles.system.createDirectories(dir)
        val safe = item.name.replace(Regex("[/\\\\:*?\"<>|\\x00-\\x1f]"), "_").trim().ifBlank { "recording" }
        val ext = item.audio.ext.ifBlank { "m4a" }
        val dest = dir / "$safe.$ext"
        KFiles.system.copy(item.audio.file, dest)
        dest
    }.getOrNull()

    fun checkLeftovers() {
        val id = documentId
        if (id.isEmpty()) return
        if (Recording.leftovers(id).isNotEmpty()) {
            editor.showNotice(
                text("recording_recovery_kept"),
                text("recording_recovery_title") to { recoveryOpen = true },
                durationMs = 10_000L,
            )
        }
    }

    private fun openAppSettings() {
        val url = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return
        UIApplication.sharedApplication.openURL(url, emptyMap<Any?, Any?>(), null)
    }

    private companion object {
        const val INK_TAP_PT = 14.0
    }
}
