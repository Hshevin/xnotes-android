package com.xnotes.iosapp.audio

import com.xnotes.core.audio.AudioPill
import com.xnotes.core.geometry.Pt
import kotlin.test.*

internal class PlaybackTest : AudioTest() {
    private val session get() = assertNotNull(Playback.session)
    private val sound get() = assertNotNull(device.sound)

    @Test fun speedCyclesAcrossSessionsAndCompletionResetsTheNextPlay() {
        val pill = editor.pill()
        Playback.open(editor, pill, from = 3400)
        assertEquals(Triple<Int?, Int, Int>(1, -1, 3400), editor.playheads.single())
        assertTrue(pill.playing)
        assertEquals(3400, sound.position)
        assertEquals(listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 0.75f), Playback.SPEEDS)
        for (rate in Playback.SPEEDS.drop(1)) {
            Playback.cycleSpeed()
            assertEquals(rate, sound.speed)
        }
        Playback.userMoved(other)
        assertTrue(Playback.follow)
        Playback.userMoved(editor)
        assertFalse(Playback.follow)
        sound.finish(true)
        assertEquals(pill.audio.durationMs, session.position)
        assertEquals(session.position, pill.playhead)
        assertFalse(pill.playing)
        assertEquals(0, device.timerCount)
        assertNull(device.interrupts)
        Playback.play()
        assertEquals(0, sound.position)
        assertTrue(pill.playing)
        assertEquals(0.75f, sound.speed)
        sound.finish(true)
        Playback.close()
        assertEquals(-1, pill.playhead)
        assertNull(editor.playheads.last().first)
        Playback.open(editor, pill)
        assertTrue(Playback.follow)
        assertEquals(0, session.position)
        assertEquals(0.75f, sound.speed)
        Playback.cycleSpeed()
        assertEquals(1f, sound.speed)
    }

    @Test fun positionUsesOriginalKeySurvivesReloadAndForgetsLastSecond() {
        val pill = editor.pill()
        val id = editor.documentId
        val key = editor.audioPositionKey(pill.rid)
        Playback.open(editor, pill)
        sound.position = 7632
        editor.documentId = other.documentId
        Playback.close()
        assertEquals(7632, AudioPositions(defaults).get(key))
        Playback.positions = AudioPositions(defaults)
        Playback.open(editor, pill, play = false)
        assertEquals(0, session.position)
        Playback.close()
        editor.documentId = id
        Playback.open(editor, pill, play = false)
        assertEquals(7632, session.position)
        Playback.seek(session.duration - 1001)
        Playback.close()
        assertEquals(18999, AudioPositions(defaults).get(key))
        Playback.open(editor, pill, from = 19000, play = false)
        Playback.close()
        assertEquals(0, AudioPositions(defaults).get(key))
    }

    @Test fun eachTickUpdatesInkButPillOnlyChangesOnAWaveformStepOrSecond() {
        val pill = editor.pill(ms = 120000)
        Playback.open(editor, pill)
        val opening = editor.paints
        sound.position = 300
        device.advance(99)
        assertEquals(0, session.position)
        device.advance(1)
        assertEquals(300, pill.playhead)
        assertEquals(Triple<Int?, Int, Int>(1, 0, 300), editor.playheads.last())
        assertEquals(opening, editor.paints)
        sound.position = 600
        device.advance(100)
        assertEquals(opening + 1, editor.paints)
        sound.position = 950
        device.advance(100)
        assertEquals(opening + 1, editor.paints)
        sound.position = 1000
        device.advance(100)
        assertEquals(opening + 2, editor.paints)
        editor.items.clear()
        device.advance(100)
        assertNull(Playback.session)
        assertTrue(sound.stopped)
        assertEquals(0, device.timerCount)
    }

    @Test fun interruptedPlaybackPausesAndForgetsStaleCallbacks() {
        val first = editor.pill()
        Playback.open(editor, first)
        val previous = sound
        val interrupt = device.interrupts!!
        previous.position = 7200
        interrupt()
        assertFalse(first.playing)
        assertFalse(previous.running)
        assertEquals(7200, session.position)
        assertEquals(7200, AudioPositions(defaults).get(editor.audioPositionKey(first.rid)))
        assertNull(device.interrupts)
        assertEquals(0, device.timerCount)
        Playback.open(other, other.pill())
        assertTrue(previous.stopped)
        previous.finish(false)
        interrupt()
        Playback.closeFor(editor)
        assertTrue(session.playing)
        assertEquals(0, other.failures)
        sound.finish(false)
        assertNull(Playback.session)
        assertEquals(1, other.failures)
        device.playable = false
        Playback.open(editor, first)
        assertNull(Playback.session)
        assertEquals(1, editor.failures)
    }

    @Test fun closeIfGoneWaitsForMovesAndOnlyClosesTheSameSession() {
        val pill = editor.pill()
        Playback.open(editor, pill, play = false)
        editor.items.clear()
        Playback.closeIfGone(editor)
        editor.items += pill
        val second = other.pill()
        Playback.open(other, second, play = false)
        other.items.clear()
        Playback.closeIfGone(other)
        other.items += second
        waitForAudioBarrier()
        assertSame(second, session.item)
        other.items.clear()
        Playback.closeIfGone(editor)
        waitForAudioBarrier()
        assertSame(second, session.item)
        Playback.closeIfGone(other)
        assertSame(second, session.item)
        waitForAudio { Playback.session == null }
        assertEquals(-1, second.playhead)
        assertTrue(sound.stopped)
    }

    private fun waitForAudioBarrier() {
        var settled = false
        platform.darwin.dispatch_async(platform.darwin.dispatch_get_main_queue()) { settled = true }
        waitForAudio { settled }
    }

    @Test fun tapSeekSkipAndInkLeadInUseTheSharedGeometryAndTiming() {
        val pill = editor.pill()
        val disc = Pt(18.0, 20.0)
        Playback.tap(editor, pill, disc)
        assertTrue(session.playing)
        Playback.tap(editor, pill, disc)
        assertFalse(session.playing)
        val bar = Pt(110.0, 30.0)
        Playback.tap(editor, pill, bar)
        assertEquals(AudioPill.seekAt(pill, bar), session.position)
        assertTrue(session.playing)
        Playback.skip(Int.MAX_VALUE)
        assertEquals(session.duration, sound.position)
        Playback.skip(Int.MIN_VALUE)
        assertEquals(0, sound.position)
        Playback.seek(999, exact = false)
        assertEquals(999, session.position)
        Playback.open(editor, pill, from = 3000, play = false)
        Playback.playFromMoment(8500)
        assertEquals(5500, sound.position)
        assertTrue(sound.running)
        Playback.playFromMoment(1500)
        assertEquals(0, sound.position)
    }

    @Test fun recordingTakesThePlayerOnlyAfterPermissionAndBlocksPlaybackEvenWhenPaused() {
        val pill = editor.pill()
        Playback.open(editor, pill)
        val previous = sound
        device.permission = null
        Recording.start(other, "talk")
        assertTrue(session.playing)
        device.answer!!(true)
        assertNull(Playback.session)
        assertTrue(previous.stopped)
        assertEquals(true, device.recording)
        Playback.open(editor, pill)
        Recording.pause()
        Playback.open(editor, pill)
        assertEquals(2, editor.busy)
        assertNull(Playback.session)
        Recording.discard()
        Playback.open(editor, pill)
        assertTrue(session.playing)
        Recording.restoreDiscarded()
        assertNull(Playback.session)
        assertTrue(Recording.session!!.paused)
    }
}
