package com.xnotes.iosapp.audio

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.AudioData
import com.xnotes.core.model.AudioItem
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgTextMeasurer
import okio.Path
import platform.Foundation.NSThread
import platform.Foundation.NSUserDefaults
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue

internal class FakeDevice(val root: Path) : AudioDevice {
    override val directory = root / "recordings"
    var time = 0L
    var space = 1L shl 30
    var permission: Boolean? = true
    var answer: ((Boolean) -> Unit)? = null
    var interrupts: (() -> Unit)? = null
    var recording: Boolean? = null
    var level: Float? = 0.25f
    var recordable = true
    var playable = true
    var sound: Sound? = null
    private val tone by lazy { (root / "tone.aac").also { tone(it) } }
    private class Timer(var at: Long, val period: Long, val action: () -> Unit)
    private val timers = mutableSetOf<Timer>()
    val timerCount get() = timers.size

    override fun now() = 1_700_000_000_000L + time
    override fun uptime() = time
    override fun freeBytes() = space

    override fun requestPermission(done: (Boolean) -> Unit) {
        val granted = permission
        if (granted == null) answer = done else done(granted)
    }

    override fun activate(recording: Boolean, interrupt: () -> Unit): AutoCloseable {
        check(this.recording == null)
        this.recording = recording
        interrupts = interrupt
        return AutoCloseable {
            interrupts = null
            this.recording = null
        }
    }

    override fun timer(ms: Long, repeat: Boolean, tick: () -> Unit): AutoCloseable {
        val timer = Timer(time + ms, if (repeat) ms else 0L, tick)
        timers.add(timer)
        return AutoCloseable { timers.remove(timer) }
    }

    fun advance(ms: Long) {
        val until = time + ms
        while (true) {
            val timer = timers.minByOrNull { it.at } ?: break
            if (timer.at > until) break
            time = timer.at
            if (timer.period > 0) timer.at += timer.period else timers.remove(timer)
            timer.action()
        }
        time = until
    }

    override fun recorder(file: Path): AudioRecorder {
        check(!KFiles.system.exists(file))
        return object : AudioRecorder {
            override fun record(): Boolean {
                check(recording == true)
                if (!recordable) return false
                if (!KFiles.system.exists(file)) KFiles.system.copy(tone, file)
                return true
            }
            override fun level() = level
            override fun pause() {}
            override fun stop() {}
        }
    }

    inner class Sound(val finish: (Boolean) -> Unit) : AudioPlayer {
        override var position = 0
        override var speed = 1f
        var running = false
        var stopped = false
        override fun play(): Boolean {
            check(recording == false)
            running = playable
            return running
        }
        override fun pause() { running = false }
        override fun stop() { running = false; stopped = true }
    }

    override fun player(file: Path, finished: (Boolean) -> Unit) = Sound(finished).also { sound = it }
}

internal class AudioEditor(root: Path) : RecordOwner, AudioOwner {
    override var documentId = Uuids.random()
    override var recordingDir = root / documentId
    var accept = true
    val items = mutableListOf<AudioItem>()
    val messages = mutableListOf<RecordingMessage>()
    val playheads = mutableListOf<Triple<Int?, Int, Int>>()
    var moves = 0
    var main = true
    var paints = 0
    var failures = 0
    var busy = 0

    override fun freshRecordingId() = (items.maxOfOrNull { it.rid } ?: 0) + 1
    override fun placeRecording(audio: AudioData, name: String, rid: Int): AudioItem? {
        if (!accept || items.any { it.rid == rid }) return null
        return AudioItem(audio, Rect(0.0, 0.0, 200.0, 40.0), name, rid, CgTextMeasurer).also { items += it }
    }
    fun pill(ms: Int = 20_000) = checkNotNull(placeRecording(
        AudioData(recordingDir / "x.aac", "aac", ms, byteArrayOf()), "pill", freshRecordingId(),
    ))

    override fun recordingMoved(item: AudioItem, audio: AudioData) {
        main = main && NSThread.isMainThread
        item.audio = audio
        moves++
    }
    override fun recordingMessage(message: RecordingMessage) { messages += message }
    override fun audioRepaint(item: AudioItem) { paints++ }
    override fun holdsAudio(item: AudioItem) = item in items
    override fun audioPositionKey(rid: Int) = "$documentId:$rid"
    override fun audioFailed() { failures++ }
    override fun audioBusy() { busy++ }
    override fun audioPlayhead(rid: Int?, from: Int, to: Int) { playheads += Triple(rid, from, to) }
}

internal abstract class AudioTest {
    val fs = KFiles.system
    val root = KFiles.tempDirectory() / "audio-test-${Uuids.random()}"
    val device = FakeDevice(root)
    val editor = AudioEditor(root)
    val other = AudioEditor(root)
    private val suite = Uuids.random()
    val defaults = NSUserDefaults(suiteName = suite)
    private val original = Playback.positions

    @BeforeTest fun prepare() {
        fs.createDirectories(device.directory)
        audioDevice = device
        Playback.positions = AudioPositions(defaults)
    }

    @AfterTest fun cleanup() {
        try {
            Playback.close()
            while (Playback.speed != 1f) Playback.cycleSpeed()
            Playback.follow = true
            Recording.discard()
            device.advance(15_000)
            assertTrue(device.timerCount == 0 && device.interrupts == null)
        } finally {
            audioDevice = IosAudioDevice
            Playback.positions = original
            defaults.removePersistentDomainForName(suite)
            fs.deleteRecursively(root)
        }
    }
}
