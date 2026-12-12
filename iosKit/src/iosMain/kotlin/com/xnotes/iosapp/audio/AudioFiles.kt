@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp.audio

import com.xnotes.core.model.AudioData
import com.xnotes.format.DocumentCodec
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import kotlinx.cinterop.*
import okio.Path
import platform.AVFAudio.AVAudioFile
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSURL
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun Path.audioUrl() = NSURL.fileURLWithPath(toString())

internal object AudioFiles {
    private val fs = KFiles.system
    private val worker = dispatch_queue_create("com.xnotes.audio", null)
    private const val MAX_BYTES = 1L shl 30

    /** Keep an attachment byte for byte, only if the player can open it. */
    fun attach(source: Path, dir: Path): AudioData? {
        val ext = DocumentCodec.audioExt(source.name.substringAfterLast('.', ""))
        val file = dir / "aud-${Uuids.random()}.$ext"
        return runCatching {
            val size = fs.metadata(source).size
            if (size == null || size !in 1..MAX_BYTES) return null
            fs.createDirectories(dir)
            fs.copy(source, file)
            check(fs.metadata(file).size == size)
            AudioData(file, ext, checkNotNull(duration(file)), ByteArray(0))
        }.getOrElse {
            runCatching { fs.delete(file) }
            null
        }
    }

    internal fun duration(file: Path): Int? = runCatching {
        val player = AVAudioPlayer(contentsOfURL = file.audioUrl(), error = null)
        val ms = (player.duration * 1000).roundToInt().takeIf { it > 0 } ?: return null
        adts(file)?.durationMs ?: ms
    }.getOrNull()

    internal class Adts(val bytes: Long, val frames: Long, val sampleRate: Int) {
        val durationMs get() = (frames * 1000.0 / sampleRate).roundToInt()
    }

    /** VBR ADTS has no duration field. Count complete frames, ignoring a torn final write. */
    internal fun adts(path: Path): Adts? = fs.read(path) {
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val h = ByteArray(7)
        var rate = 0
        var bytes = 0L
        var frames = 0L
        while (request(7)) {
            readFully(h)
            if (h[0].toInt() != -1 || h[1].toInt() and 0xf6 != 0xf0) return@read null
            val hz = rates.getOrNull((h[2].toInt() shr 2) and 15) ?: return@read null
            if (rate != 0 && rate != hz) return@read null
            rate = hz
            val size = ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 255) shl 3) or
                ((h[5].toInt() shr 5) and 7)
            if (size <= 7 || !request(size - 7L)) break
            skip(size - 7L)
            frames += 1024L * ((h[6].toInt() and 3) + 1)
            bytes += size
        }
        if (frames > 0) Adts(bytes, frames, rate) else null
    }

    fun peaks(audio: AudioData, done: (ByteArray?) -> Unit) {
        dispatch_async(worker) {
            val peaks = runCatching { readPeaks(audio.file) }.getOrNull()
            dispatch_async(dispatch_get_main_queue()) { done(peaks) }
        }
    }

    /** Recovered recordings have no meter samples. Read their waveform even if remuxing failed. */
    internal fun finish(audio: AudioData, done: (AudioData) -> Unit) {
        dispatch_async(worker) {
            val out = checkNotNull(audio.file.parent) / "aud-${Uuids.random()}.m4a"
            val ms = runCatching { remux(audio.file, out) }.getOrNull()
            if (ms == null) runCatching { fs.delete(out) }
            val converted = if (ms == null) audio else AudioData(out, "m4a", ms, audio.peaks)
            val result = if (converted.peaks.isNotEmpty()) converted else {
                val peaks = runCatching { readPeaks(converted.file) }.getOrNull()
                converted.withPeaks(peaks ?: ByteArray(AudioData.PEAK_BINS) { 40 })
            }
            if (result !== audio) dispatch_async(dispatch_get_main_queue()) { done(result) }
        }
    }

    /** For a long recording sample at most the first 400 ms of each slice. */
    private fun readPeaks(path: Path): ByteArray? {
        val file = AVAudioFile(forReading = path.audioUrl(), error = null)
        try {
            val format = file.processingFormat
            val count = adts(path)?.frames ?: file.length
            if (count <= 0) return null
            val levels = FloatArray(AudioData.PEAK_BINS)
            val maxFrames = (format.sampleRate * 0.4).toInt().coerceIn(1, 192_000)
            val buffer = AVAudioPCMBuffer(format, maxFrames.toUInt())
            var read = false
            for (i in levels.indices) {
                val start = i * count / levels.size
                val frames = ((i + 1) * count / levels.size - start).coerceIn(1, maxFrames.toLong())
                if (file.framePosition != start) file.framePosition = start
                if (!file.readIntoBuffer(buffer, frames.toUInt(), null)) return null
                val n = buffer.frameLength.toInt()
                if (n == 0) break
                read = true
                val data = buffer.floatChannelData ?: return null
                var peak = 0f
                for (ch in 0 until format.channelCount.toInt()) {
                    val samples = data[ch] ?: return null
                    for (j in 0 until n) peak = maxOf(peak, abs(samples[j]))
                }
                levels[i] = peak
            }
            return if (read) waveform(levels) else null
        } finally {
            file.close()
        }
    }

    internal fun waveform(levels: FloatArray): ByteArray {
        if (levels.isEmpty()) return ByteArray(AudioData.PEAK_BINS)
        val top = levels.maxOrNull() ?: 0f
        if (top > 0f) for (i in levels.indices) levels[i] = sqrt(levels[i] / top)
        return AudioData.peaksOf(levels)
    }
}
