package com.xnotes.iosapp.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.model.AudioData
import com.xnotes.core.model.AudioItem
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.SyncMark
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import okio.Path

internal interface RecordOwner {
    val documentId: String
    val recordingDir: Path
    fun freshRecordingId(): Int
    fun placeRecording(audio: AudioData, name: String, rid: Int): AudioItem?
    fun recordingMoved(item: AudioItem, audio: AudioData)
    fun recordingMessage(message: RecordingMessage)
}

internal enum class RecordingMessage { NO_PERMISSION, FAILED, LOW_STORAGE, DISCARDED }

/** The document and its working files must still belong to the editor when a callback arrives. */
internal class RecordingTarget(val owner: RecordOwner) {
    val id = owner.documentId
    val dir = owner.recordingDir
    fun current() = owner.documentId == id && owner.recordingDir == dir
}

internal object Recording {
    private const val MIN_FREE_BYTES = 100L shl 20
    private const val UNDO_MS = 15_000L

    class Session internal constructor(internal val target: RecordingTarget, internal val log: RecordingLog) {
        val owner get() = target.owner
        val rid get() = log.rid
        val name get() = log.name
        var seconds by mutableIntStateOf(0)
            private set
        var paused by mutableStateOf(true)
            private set
        var level by mutableFloatStateOf(0f)
            private set

        private var accumulated = 0L
        private var since = 0L
        private var levels = FloatArray(1024)
        private var count = 0
        internal var run = 0

        fun elapsedMs(): Long = accumulated + if (paused) 0L else audioDevice.uptime() - since

        internal fun begin() {
            since = audioDevice.uptime()
            paused = false
        }

        internal fun hold() {
            accumulated = elapsedMs()
            seconds = (accumulated / 1000).toInt()
            level = 0f
            paused = true
        }

        internal fun sample(value: Float) {
            level = value
            if (count == levels.size) levels = levels.copyOf(count * 2)
            levels[count++] = value
            seconds = (elapsedMs() / 1000).toInt()
        }

        internal fun waveform() = AudioFiles.waveform(levels.copyOf(count))
    }

    var session by mutableStateOf<Session?>(null)
        private set
    private var requesting: RecordingTarget? = null
    private var recorder: AudioRecorder? = null
    private var active: AutoCloseable? = null
    private var timer: AutoCloseable? = null
    private val placed = mutableSetOf<Path>()
    private val discarded = linkedMapOf<Session, Undo>()

    private class Undo(val until: Long, val expiry: AutoCloseable)

    fun start(owner: RecordOwner, name: String) {
        if (session != null || requesting != null) return
        val target = RecordingTarget(owner)
        requesting = target
        audioDevice.requestPermission { granted ->
            if (requesting !== target) return@requestPermission
            requesting = null
            if (!target.current() || session != null) return@requestPermission
            if (!granted) return@requestPermission owner.recordingMessage(RecordingMessage.NO_PERMISSION)
            Playback.close()
            val log = runCatching {
                val dir = audioDevice.directory
                KFiles.system.createDirectories(dir)
                val taken = RecordingLog.list(dir, target.id).mapTo(hashSetOf()) { it.rid }
                var rid = owner.freshRecordingId()
                while (rid in taken) rid++
                RecordingLog(dir / "${Uuids.random()}.json", target.id, rid, name, audioDevice.now()).also { it.write() }
            }.getOrNull() ?: return@requestPermission owner.recordingMessage(RecordingMessage.FAILED)
            val s = Session(target, log)
            if (!begin(s)) {
                runCatching {
                    if ((KFiles.system.metadataOrNull(log.file(0))?.size ?: 0) == 0L) log.remove()
                }
                owner.recordingMessage(RecordingMessage.FAILED)
            }
        }
    }

    private fun begin(s: Session): Boolean {
        active = audioDevice.activate(recording = true) { if (session === s) interrupt() } ?: return false
        val mic = recorder ?: audioDevice.recorder(s.log.file(s.run))
        recorder = mic
        if (mic == null || !mic.record()) {
            endRun(s)
            deactivate()
            return false
        }
        session = s
        s.begin()
        var nextCheck = audioDevice.uptime() + 5000
        timer = audioDevice.timer(50, repeat = true) {
            if (session !== s || s.paused) return@timer
            val level = mic.level()
            if (audioDevice.uptime() >= nextCheck || level == null) {
                nextCheck = audioDevice.uptime() + 5000
                if ((audioDevice.freeBytes() ?: Long.MAX_VALUE) < MIN_FREE_BYTES) {
                    stop()
                    if (s.target.current()) s.owner.recordingMessage(RecordingMessage.LOW_STORAGE)
                    return@timer
                }
            }
            if (level == null) interrupt() else s.sample(level)
        }
        return true
    }

    fun pause() {
        val s = session ?: return
        if (s.paused) return
        s.hold()
        recorder?.pause()
        deactivate()
    }

    /** An interruption can close the recorder. Resuming begins a fresh ADTS run beside the first. */
    private fun interrupt() {
        val s = session ?: return
        pause()
        endRun(s)
    }

    private fun endRun(s: Session) {
        recorder?.stop()
        recorder = null
        if (KFiles.system.exists(s.log.file(s.run))) s.run++
    }

    private fun deactivate() {
        timer?.close()
        timer = null
        active?.close()
        active = null
    }

    fun resume() {
        val s = session ?: return
        if (!s.paused || !s.target.current()) return
        if (!begin(s)) s.owner.recordingMessage(RecordingMessage.FAILED)
    }

    fun toggle() {
        if (session?.paused == true) resume() else pause()
    }

    private fun end(): Session? {
        requesting = null
        val s = session ?: return null
        session = null
        s.hold()
        endRun(s)
        deactivate()
        return s
    }

    fun stop() {
        val s = end() ?: return
        if (!s.target.current()) return
        val parts = runCatching { s.log.parts(recovering = false) }.getOrDefault(emptyList())
        if (!place(s.target, s.log, parts, s.elapsedMs().toMs(), s.waveform())) {
            s.owner.recordingMessage(RecordingMessage.FAILED)
        }
    }

    fun stopFor(owner: RecordOwner) {
        if (requesting?.owner === owner) requesting = null
        if (session?.owner === owner) stop()
    }

    fun discard() {
        val s = end() ?: return
        val log = s.log.copy(discardAfter = audioDevice.now() + UNDO_MS)
        runCatching { log.write() }
        val until = audioDevice.uptime() + UNDO_MS
        val expiry = audioDevice.timer(UNDO_MS, repeat = false) { expire(s) }
        discarded[s] = Undo(until, expiry)
        if (s.target.current()) s.owner.recordingMessage(RecordingMessage.DISCARDED)
    }

    private fun expire(s: Session) {
        discarded.remove(s)?.expiry?.close() ?: return
        runCatching { s.log.remove() }
    }

    fun restoreDiscarded() {
        if (session != null || requesting != null) return
        val s = discarded.keys.lastOrNull() ?: return
        val undo = discarded.getValue(s)
        if (audioDevice.uptime() >= undo.until) return expire(s)
        if (!s.target.current()) return
        if (runCatching { s.log.write() }.isFailure) return s.owner.recordingMessage(RecordingMessage.FAILED)
        undo.expiry.close()
        discarded.remove(s)
        Playback.close()
        session = s
    }

    fun markFor(owner: RecordOwner): SyncMark? {
        val s = session ?: return null
        if (s.owner !== owner || s.paused || !s.target.current()) return null
        return SyncMark(s.rid, s.elapsedMs().toMs())
    }

    fun stamp(owner: RecordOwner, items: List<CanvasItem>) {
        val mark = markFor(owner) ?: return
        for (item in items) if (item !is AudioItem && item.sync == null) item.sync = mark
    }

    class Leftover internal constructor(internal val log: RecordingLog, internal val parts: List<RecordingLog.Part>) {
        val name get() = log.name
        val startedAt get() = log.startedAt
        val rid get() = log.rid
        val durationMs = parts.sumOf { it.durationMs.toLong() }.toMs()
    }

    private fun inUse(log: RecordingLog) =
        session?.log?.path == log.path || discarded.keys.any { it.log.path == log.path }

    fun leftovers(documentId: String): List<Leftover> =
        RecordingLog.list(audioDevice.directory, documentId).mapNotNull { log ->
            if (inUse(log) || log.path in placed) return@mapNotNull null
            if (log.discardAfter != null) {
                if (audioDevice.now() >= log.discardAfter) runCatching { log.remove() }
                return@mapNotNull null
            }
            val parts = runCatching { log.parts(recovering = true) }.getOrNull() ?: return@mapNotNull null
            if (parts.isEmpty()) null else Leftover(log, parts)
        }.sortedBy { it.startedAt }

    private fun available(log: RecordingLog) = !inUse(log) && log.path !in placed &&
        log.path.parent == audioDevice.directory && log.discardAfter == null && RecordingLog.read(log.path) == log

    fun recover(owner: RecordOwner, leftover: Leftover): Boolean {
        val log = leftover.log
        if (owner.documentId != log.documentId || !available(log)) return false
        return place(RecordingTarget(owner), log, leftover.parts, leftover.durationMs, ByteArray(0))
    }

    fun discard(leftover: Leftover) {
        if (available(leftover.log)) runCatching { leftover.log.remove() }
    }

    /** A saved pill acknowledges its own journal. An absent pill might still be undone. */
    fun saved(documentId: String, rids: Set<Int>) {
        if (rids.isEmpty()) return
        for (log in RecordingLog.list(audioDevice.directory, documentId)) {
            if (log.rid !in rids || inUse(log) || log.discardAfter != null) continue
            if (log.placed || log.path in placed) runCatching {
                log.remove()
                placed.remove(log.path)
            }
        }
    }

    private fun place(
        target: RecordingTarget, log: RecordingLog, parts: List<RecordingLog.Part>, duration: Int, peaks: ByteArray,
    ): Boolean {
        if (duration <= 0 || parts.isEmpty() || !target.current()) return false
        val file = runCatching { log.copyTo(target.dir, parts) }.getOrNull() ?: return false
        val audio = AudioData(file, "aac", duration, peaks)
        val owner = target.owner
        val item = runCatching { owner.placeRecording(audio, log.name, log.rid) }.getOrNull()
        if (item == null) {
            runCatching { KFiles.system.delete(file) }
            return false
        }
        placed += log.path
        runCatching { log.copy(placed = true).write() }
        AudioFiles.finish(audio) { result ->
            if (target.current() && item.audio.file == file && item.rid == log.rid &&
                (owner !is AudioOwner || owner.holdsAudio(item))) {
                owner.recordingMoved(item, result)
            } else if (result.file != file) {
                runCatching { KFiles.system.delete(result.file) }
            }
        }
        return true
    }

    private fun Long.toMs(): Int = coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
}
