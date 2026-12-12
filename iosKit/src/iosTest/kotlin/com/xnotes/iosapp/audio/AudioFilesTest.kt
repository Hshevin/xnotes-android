@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp.audio

import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.*
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolDefaults
import com.xnotes.core.stroke.Sample
import com.xnotes.format.CanvasCodec
import com.xnotes.format.DocumentCodec
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import kotlinx.cinterop.*
import okio.Path
import platform.AVFAudio.*
import platform.Foundation.*
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.*

/** One second with a quiet first half, using the recorder's encoder settings without a microphone. */
internal fun tone(path: Path) {
    val file = AVAudioFile(forWriting = path.audioUrl(), settings = IosAudioDevice.settings, error = null)
    try {
        val buffer = AVAudioPCMBuffer(file.processingFormat, 44_100u)
        buffer.frameLength = 44_100u
        val data = checkNotNull(buffer.floatChannelData?.get(0))
        for (i in 0 until 44_100) {
            val amplitude = if (i < 22_050) 0.05 else 0.8
            data[i] = (amplitude * sin(2 * PI * 440 * i / 44_100)).toFloat()
        }
        assertTrue(file.writeFromBuffer(buffer, null))
    } finally { file.close() }
}

internal fun waitForAudio(condition: () -> Boolean) {
    val limit = NSProcessInfo.processInfo.systemUptime + 5.0
    while (!condition() && NSProcessInfo.processInfo.systemUptime < limit) {
        NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.01))
    }
    assertTrue(condition())
}

class AudioFilesTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "audio-${Uuids.random()}"
    private val source = root / "tone.aac"
    private val dir = root / "assets"

    @BeforeTest fun setup() {
        fs.createDirectories(dir)
        tone(source)
    }

    @AfterTest fun cleanup() = fs.deleteRecursively(root)

    private fun checkWaveform(audio: AudioData) {
        var result: ByteArray? = null
        var main = false
        var done = false
        AudioFiles.peaks(audio) {
            main = NSThread.isMainThread
            result = it
            done = true
        }
        waitForAudio { done }
        assertTrue(main)
        val peaks = assertNotNull(result)
        assertEquals(AudioData.PEAK_BINS, peaks.size)
        assertEquals(255, peaks.maxOf { it.toInt() and 255 })
        assertTrue((peaks[64].toInt() and 255) in 20..110)
        assertTrue((peaks[192].toInt() and 255) > 180)
    }

    @Test fun copiesAndDecodesAdts() {
        val audio = assertNotNull(AudioFiles.attach(source, dir))
        assertEquals(dir, audio.file.parent)
        assertEquals("aac", audio.ext)
        assertTrue(audio.durationMs in 950..1150, "ADTS duration ${audio.durationMs}")
        assertContentEquals(fs.read(source) { readByteArray() }, fs.read(audio.file) { readByteArray() })
        assertTrue(audio.peaks.isEmpty())
        checkWaveform(audio)
    }

    @Test fun remuxPreservesEveryAacPacketAndPlaysWithTheBundleTempName() {
        val segment = fs.read(source) { readByteArray() }
        fs.write(source) { repeat(7) { write(segment) } }
        val out = root / "test.m4a"
        val duration = assertNotNull(remux(source, out))
        val payload = okio.Buffer()
        var frames = 0
        fs.read(source) {
            while (!exhausted()) {
                val header = readByteArray(7)
                assertEquals(255, header[0].toInt() and 255)
                assertEquals(0xf1, header[1].toInt() and 0xf7)
                assertEquals(4, (header[2].toInt() shr 2) and 15)
                assertEquals(1, ((header[2].toInt() and 1) shl 2) or ((header[3].toInt() shr 6) and 3))
                val length = ((header[3].toInt() and 3) shl 11) or
                    ((header[4].toInt() and 255) shl 3) or ((header[5].toInt() shr 5) and 7)
                payload.write(readByteArray((length - 7).toLong()))
                frames++
            }
        }
        // Core Audio deducts the AAC encoder's 2112 priming samples on M4A playback.
        val expected = (frames * 1024 - 2112) * 1000 / 44_100
        assertTrue(duration in expected - 1..expected + 1, "M4A duration $duration, expected $expected")
        assertTrue(fs.read(out) { readByteString() }.indexOf(payload.readByteString()) >= 0)
        val attached = assertNotNull(AudioFiles.attach(out, dir))
        assertEquals("m4a", attached.ext)
        assertEquals(duration, attached.durationMs)
        val temp = root / "aud.tmp"
        fs.copy(out, temp)
        assertEquals(duration, AudioFiles.duration(temp))
    }

    @Test fun pagedAndInfiniteBundlesPreserveBothAudioFormatsAndInkMoments() {
        val out = root / "converted.m4a"
        assertNotNull(remux(source, out))
        val note = DocumentCodec(CgImageCodec, CgTextMeasurer)
        val canvas = CanvasCodec(CgImageCodec, CgTextMeasurer)
        val mark = SyncMark(7, 201)
        for (file in listOf(source, out)) {
            val audio = assertNotNull(AudioFiles.attach(file, dir)).withPeaks(ByteArray(256) { it.toByte() })
            val pill = AudioItem(audio, Rect(5.0, 5.0, 160.0, 25.0), "music", mark.rid, CgTextMeasurer)
            val ink = Stroke(Tool.PEN, ToolDefaults.configFor(Tool.PEN), listOf(
                Sample(1.0, 1.0, 0.5), Sample(10.0, 10.0, 0.5),
            )).also { it.sync = mark }
            val pageBytes = okio.Buffer()
            note.write(Document(mutableListOf(Page(600.0, 600.0, mutableListOf(pill, ink)))), pageBytes)
            val page = note.read(pageBytes, imageDir = dir).pages.single()
            val canvasBytes = okio.Buffer()
            canvas.write(InfiniteDocument().also { it.add(pill); it.add(ink) }, canvasBytes)
            val board = canvas.read(canvasBytes, imageDir = dir)
            for (items in listOf(page.items, board.items)) {
                assertEquals(mark, items.filterIsInstance<Stroke>().single().sync)
                val restored = items.filterIsInstance<AudioItem>().single()
                assertEquals(mark.rid, restored.rid)
                assertEquals(audio.ext, restored.audio.ext)
                assertEquals(audio.durationMs, AudioFiles.duration(restored.audio.file))
                assertContentEquals(audio.peaks, restored.audio.peaks)
                assertContentEquals(fs.read(file) { readByteArray() }, fs.read(restored.audio.file) { readByteArray() })
                val player = assertNotNull(IosAudioDevice.player(restored.audio.file) {})
                player.speed = 1.5f
                assertEquals(1.5f, player.speed)
                player.stop()
                checkWaveform(restored.audio)
            }
        }
    }

    @Test fun notificationFiltersAndCleanupUseTheNativeNotificationCenter() {
        val center = NSNotificationCenter()
        var playback = 0
        var recording = 0
        val player = IosAudioDevice.observeInterruptions(center, false) { playback++ }
        val mic = IosAudioDevice.observeInterruptions(center, true) { recording++ }
        fun post(name: String?, key: String?, reason: ULong) {
            center.postNotificationName(name, null, mapOf(key to NSNumber.numberWithUnsignedLongLong(reason)))
        }
        post(AVAudioSessionInterruptionNotification, AVAudioSessionInterruptionTypeKey, AVAudioSessionInterruptionTypeEnded)
        post(AVAudioSessionRouteChangeNotification, AVAudioSessionRouteChangeReasonKey, AVAudioSessionRouteChangeReasonNewDeviceAvailable)
        assertEquals(0, playback)
        post(AVAudioSessionRouteChangeNotification, AVAudioSessionRouteChangeReasonKey, AVAudioSessionRouteChangeReasonOldDeviceUnavailable)
        center.postNotificationName(UIApplicationDidEnterBackgroundNotification, null)
        assertEquals(2, playback)
        assertEquals(0, recording)
        post(AVAudioSessionInterruptionNotification, AVAudioSessionInterruptionTypeKey, AVAudioSessionInterruptionTypeBegan)
        player.close()
        mic.close()
        post(AVAudioSessionInterruptionNotification, AVAudioSessionInterruptionTypeKey, AVAudioSessionInterruptionTypeBegan)
        assertEquals(3, playback)
        assertEquals(1, recording)
    }

    @Test fun rejectsMissingEmptyAndNonAudioFilesAndRemovesCopies() {
        val bad = root / "bad.aac"
        assertNull(AudioFiles.attach(bad, dir))
        fs.write(bad) {}
        assertNull(AudioFiles.attach(bad, dir))
        fs.write(bad) { writeUtf8("no audio") }
        assertNull(AudioFiles.attach(bad, dir))
        assertNull(IosAudioDevice.player(bad) {})
        var complete = false
        var result: ByteArray? = byteArrayOf()
        AudioFiles.peaks(AudioData(bad, "aac", 500, byteArrayOf())) {
            result = it
            complete = true
        }
        waitForAudio { complete }
        assertNull(result)
        assertTrue(fs.list(dir).isEmpty())
        assertTrue(fs.exists(bad))
    }
}
