@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp.audio

import com.xnotes.storage.ios.IosStorageLocations
import okio.Path
import platform.AVFAudio.*
import platform.AudioToolbox.kAudioFileAAC_ADTSType
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.Foundation.*
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.math.pow
import kotlin.math.roundToInt

internal interface AudioRecorder {
    fun record(): Boolean
    fun pause()
    fun stop()
    fun level(): Float?
}

internal interface AudioPlayer {
    var position: Int
    var speed: Float
    fun play(): Boolean
    fun pause()
    fun stop()
}

internal interface AudioDevice {
    val directory: Path
    fun now(): Long
    fun uptime(): Long
    fun freeBytes(): Long?
    fun requestPermission(done: (Boolean) -> Unit)
    fun recorder(file: Path): AudioRecorder?
    fun player(file: Path, finished: (Boolean) -> Unit): AudioPlayer?
    fun activate(recording: Boolean, interrupt: () -> Unit): AutoCloseable?
    fun timer(ms: Long, repeat: Boolean, tick: () -> Unit): AutoCloseable
}

internal var audioDevice: AudioDevice = IosAudioDevice

internal object IosAudioDevice : AudioDevice {
    override val directory get() = IosStorageLocations.`private` / "recordings"
    override fun now() = (NSDate().timeIntervalSince1970 * 1000).toLong()
    override fun uptime() = (NSProcessInfo.processInfo.systemUptime * 1000).toLong()
    override fun freeBytes(): Long? {
        val info = NSFileManager.defaultManager.attributesOfFileSystemForPath(directory.toString(), null)
        return (info?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue
    }

    override fun timer(ms: Long, repeat: Boolean, tick: () -> Unit): AutoCloseable {
        val timer = NSTimer.timerWithTimeInterval(ms / 1000.0, repeats = repeat) { tick() }
        NSRunLoop.mainRunLoop.addTimer(timer, NSRunLoopCommonModes)
        return AutoCloseable { timer.invalidate() }
    }

    override fun requestPermission(done: (Boolean) -> Unit) {
        AVAudioApplication.requestRecordPermissionWithCompletionHandler { granted ->
            dispatch_async(dispatch_get_main_queue()) { done(granted) }
        }
    }

    internal val settings = mapOf<Any?, Any>(
        AVAudioFileTypeKey to kAudioFileAAC_ADTSType.toInt(),
        AVFormatIDKey to kAudioFormatMPEG4AAC.toInt(),
        AVSampleRateKey to 44_100.0,
        AVEncoderBitRateKey to 64_000,
        AVNumberOfChannelsKey to 1,
    )

    override fun recorder(file: Path): AudioRecorder? = runCatching {
        val mic = AVAudioRecorder(file.audioUrl(), settings, null)
        mic.meteringEnabled = true
        object : AudioRecorder {
            override fun record() = mic.record()
            override fun pause() = mic.pause()
            override fun stop() = mic.stop()
            override fun level(): Float? {
                if (!mic.recording) return null
                mic.updateMeters()
                return 10f.pow(mic.peakPowerForChannel(0u) / 20f).coerceIn(0f, 1f)
            }
        }
    }.getOrNull()

    override fun player(file: Path, finished: (Boolean) -> Unit): AudioPlayer? = runCatching {
        val player = AVAudioPlayer(contentsOfURL = file.audioUrl(), error = null)
        player.enableRate = true
        Player(player, finished)
    }.getOrNull()

    private class Player(
        private val output: AVAudioPlayer,
        finished: (Boolean) -> Unit,
    ) : AudioPlayer {
        private val delegate = object : NSObject(), AVAudioPlayerDelegateProtocol {
            override fun audioPlayerDidFinishPlaying(player: AVAudioPlayer, successfully: Boolean) = finished(successfully)
            override fun audioPlayerDecodeErrorDidOccur(player: AVAudioPlayer, error: NSError?) = finished(false)
        }
        init { output.delegate = delegate }

        override var position: Int
            get() = (output.currentTime * 1000).roundToInt()
            set(value) { output.currentTime = value / 1000.0 }
        override var speed: Float
            get() = output.rate
            set(value) { output.rate = value }
        override fun play() = output.play()
        override fun pause() = output.pause()
        override fun stop() {
            output.delegate = null
            output.stop()
        }
    }

    override fun activate(recording: Boolean, interrupt: () -> Unit): AutoCloseable? {
        val session = AVAudioSession.sharedInstance()
        val category = if (recording) AVAudioSessionCategoryRecord else AVAudioSessionCategoryPlayback
        if (!session.setCategory(category, null) || !session.setActive(true, error = null)) return null
        val observers = observeInterruptions(NSNotificationCenter.defaultCenter, recording, interrupt)
        return AutoCloseable {
            observers.close()
            session.setActive(false, withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, error = null)
        }
    }

    /** Only playback gives up audio when the app leaves the foreground or its output disappears. */
    internal fun observeInterruptions(center: NSNotificationCenter, recording: Boolean, interrupt: () -> Unit): AutoCloseable {
        val observers = mutableListOf<Any>()
        var active = true
        fun observe(name: String?, key: String? = null, reason: ULong = 0u) {
            observers += center.addObserverForName(name, null, NSOperationQueue.mainQueue) { note ->
                if (active && (key == null || (note?.userInfo?.get(key) as? NSNumber)?.unsignedLongLongValue == reason)) {
                    interrupt()
                }
            }
        }
        observe(AVAudioSessionInterruptionNotification, AVAudioSessionInterruptionTypeKey, AVAudioSessionInterruptionTypeBegan)
        if (!recording) {
            observe(AVAudioSessionRouteChangeNotification, AVAudioSessionRouteChangeReasonKey, AVAudioSessionRouteChangeReasonOldDeviceUnavailable)
            observe(UIApplicationDidEnterBackgroundNotification)
        }
        return AutoCloseable {
            active = false
            observers.forEach { center.removeObserver(it) }
        }
    }
}
