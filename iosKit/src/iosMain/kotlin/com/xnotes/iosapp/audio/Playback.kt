package com.xnotes.iosapp.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.audio.AudioPill
import com.xnotes.core.audio.SyncIndex
import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.AudioItem
import platform.Foundation.NSUserDefaults
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

internal interface AudioOwner {
    fun audioRepaint(item: AudioItem)
    fun holdsAudio(item: AudioItem): Boolean
    fun audioPositionKey(rid: Int): String?
    fun audioFailed()
    fun audioBusy()
    fun audioPlayhead(rid: Int?, from: Int, to: Int)
}

/** One player shared by all documents and windows. */
internal object Playback {
    class Session(val owner: AudioOwner, val item: AudioItem) {
        var position by mutableIntStateOf(0)
            internal set
        var playing by mutableStateOf(false)
            internal set
        val duration: Int get() = item.audio.durationMs.coerceAtLeast(0)
        internal val key = owner.audioPositionKey(item.rid)
    }

    var session by mutableStateOf<Session?>(null)
        private set
    var follow by mutableStateOf(true)
    var speed by mutableFloatStateOf(1f)
        private set
    val SPEEDS = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 0.75f)

    private var player: AudioPlayer? = null
    private var active: AutoCloseable? = null
    private var timer: AutoCloseable? = null
    internal var positions = AudioPositions()

    fun open(owner: AudioOwner, item: AudioItem, from: Int? = null, play: Boolean = true) {
        if (Recording.session != null) return owner.audioBusy()
        val current = session
        if (current?.owner === owner && current.item === item) {
            if (from != null) seek(from)
            if (play) play() else pause()
            return
        }
        close()
        val s = Session(owner, item)
        val sound = audioDevice.player(item.audio.file) { success ->
            if (session === s && s.playing) {
                if (success) completed(s) else fail(s)
            }
        } ?: return owner.audioFailed()
        val start = (from ?: s.key?.let(positions::get) ?: 0).coerceIn(0, s.duration)
        player = sound
        session = s
        follow = true
        sound.position = start
        s.position = start
        item.playhead = start
        item.playing = false
        owner.audioRepaint(item)
        owner.audioPlayhead(item.rid, -1, start)
        if (play && session === s) play()
    }

    fun play() {
        val s = session ?: return
        val sound = player ?: return
        if (s.playing) return
        if (s.position >= s.duration - 50) seek(0)
        active = audioDevice.activate(recording = false) { if (session === s) pause() } ?: return fail(s)
        sound.speed = speed
        if (!sound.play()) return fail(s)
        s.playing = true
        s.item.playing = true
        timer = audioDevice.timer(100, repeat = true) {
            if (session === s && s.playing) {
                if (!s.owner.holdsAudio(s.item)) close()
                else update(s, sound.position, force = false)
            }
        }
        s.owner.audioRepaint(s.item)
    }

    fun pause() {
        val s = session ?: return
        if (!s.playing) return
        player?.pause()
        deactivate(s)
        update(s, player?.position ?: s.position, force = true)
        remember(s)
    }

    fun toggle() {
        if (session?.playing == true) pause() else play()
    }

    /** AVAudioPlayer has a single time setter for both scrubbing and the final seek. */
    @Suppress("UNUSED_PARAMETER")
    fun seek(ms: Int, exact: Boolean = true) {
        val s = session ?: return
        val to = ms.coerceIn(0, s.duration)
        player?.position = to
        update(s, to, force = true)
    }

    fun skip(deltaMs: Int) {
        val s = session ?: return
        seek((s.position.toLong() + deltaMs).coerceIn(0, s.duration.toLong()).toInt())
    }

    fun cycleSpeed() {
        speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]
        if (session?.playing == true) player?.speed = speed
    }

    fun close() {
        val s = session ?: return
        session = null
        if (s.playing) player?.let { s.position = it.position.coerceIn(0, s.duration) }
        player?.stop()
        player = null
        deactivate(s)
        remember(s)
        s.item.playhead = -1
        s.owner.audioPlayhead(null, s.position, s.position)
        s.owner.audioRepaint(s.item)
    }

    fun userMoved(owner: AudioOwner) {
        val s = session ?: return
        if (s.owner === owner && s.playing) follow = false
    }

    fun playFromMoment(ms: Int) {
        seek(ms.coerceAtLeast(0) - SyncIndex.LEAD_IN_MS)
        play()
    }

    fun tap(owner: AudioOwner, item: AudioItem, p: Pt) {
        val s = session
        val at = if (AudioPill.onDisc(item, p)) null else AudioPill.seekAt(item, p)
        when {
            at != null -> open(owner, item, from = at)
            s?.owner === owner && s.item === item -> toggle()
            else -> open(owner, item)
        }
    }

    fun closeFor(owner: AudioOwner) {
        if (session?.owner === owner) close()
    }

    /** Let a move between pages finish before checking for a removed pill. */
    fun closeIfGone(owner: AudioOwner) {
        val s = session?.takeIf { it.owner === owner } ?: return
        dispatch_async(dispatch_get_main_queue()) {
            if (session === s && !owner.holdsAudio(s.item)) close()
        }
    }

    private fun update(s: Session, ms: Int, force: Boolean) {
        val from = s.position
        val to = ms.coerceIn(0, s.duration)
        s.position = to
        s.item.playhead = to
        if (from != to) s.owner.audioPlayhead(s.item.rid, from, to)
        val step = (s.duration / 200).coerceAtLeast(250)
        if (force || from / 1000 != to / 1000 || from / step != to / step) s.owner.audioRepaint(s.item)
    }

    private fun completed(s: Session) {
        deactivate(s)
        update(s, s.duration, force = true)
        remember(s)
    }

    private fun deactivate(s: Session) {
        s.playing = false
        s.item.playing = false
        timer?.close()
        timer = null
        active?.close()
        active = null
    }

    private fun remember(s: Session) {
        val key = s.key ?: return
        positions.put(key, if (s.position >= s.duration - 1000) 0 else s.position)
    }

    private fun fail(s: Session) {
        close()
        s.owner.audioFailed()
    }
}

/** Keep the last 500 unfinished positions on this device, outside the note. */
internal class AudioPositions(private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
    private val key = "audio.positions"
    private val entries = linkedMapOf<String, Int>()

    init {
        for (entry in defaults.stringArrayForKey(key).orEmpty().filterIsInstance<String>()) {
            val ms = entry.substringBefore(':').toIntOrNull() ?: continue
            entries[entry.substringAfter(':')] = ms
        }
    }

    fun get(id: String) = entries[id] ?: 0

    fun put(id: String, ms: Int) {
        entries.remove(id)
        if (ms > 0) entries[id] = ms
        if (entries.size > 500) entries.remove(entries.keys.first())
        defaults.setObject(entries.map { "${it.value}:${it.key}" }, key)
    }
}
