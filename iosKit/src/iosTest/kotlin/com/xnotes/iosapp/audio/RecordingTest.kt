package com.xnotes.iosapp.audio

import com.xnotes.core.model.AudioData
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.SyncMark
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolDefaults
import com.xnotes.kio.Uuids
import kotlin.test.*

internal class RecordingTest : AudioTest() {
    private val id get() = editor.documentId
    private val raw get() = fs.list(device.directory)
    private val session get() = assertNotNull(Recording.session)

    @Test fun stampsOnlyNewInkWithRunningTimeOfThisOwner() {
        val pill = editor.pill()
        Recording.start(editor, "lesson")
        val s = session
        assertSame(editor, s.owner)
        assertEquals(2, s.rid)
        assertEquals("lesson", s.name)
        Recording.start(other, "second")
        device.advance(1234)
        assertEquals(1, s.seconds)
        assertEquals(0.25f, s.level)
        assertEquals(1234L, s.elapsedMs())
        assertNull(Recording.markFor(other))
        val mark = SyncMark(s.rid, 1234)
        assertEquals(mark, Recording.markFor(editor))
        val ink = Stroke(Tool.PEN, ToolDefaults.configFor(Tool.PEN))
        val old = Stroke(Tool.PEN, ToolDefaults.configFor(Tool.PEN)).apply { sync = SyncMark(1, 10) }
        Recording.stamp(editor, listOf(ink, old, pill))
        assertEquals(mark, ink.sync)
        assertEquals(SyncMark(1, 10), old.sync)
        assertNull(pill.sync)
        Recording.toggle()
        assertTrue(s.paused)
        assertNull(Recording.markFor(editor))
        assertEquals(0f, s.level)
        assertEquals(0, device.timerCount)
        device.advance(12000)
        assertEquals(1234L, s.elapsedMs())
        Recording.toggle()
        device.advance(800)
        assertEquals(2, s.seconds)
        assertEquals(SyncMark(s.rid, 2034), Recording.markFor(editor))
        Recording.stopFor(other)
        assertSame(s, session)
    }

    @Test fun permissionIsExclusiveAndDoesNotSurviveClosingOrReplacingTheDocument() {
        device.permission = null
        Recording.start(editor, "first")
        val first = assertNotNull(device.answer)
        Recording.start(other, "second")
        assertSame(first, device.answer)
        Recording.stopFor(editor)
        Recording.start(editor, "again")
        first(true)
        assertNull(Recording.session)
        editor.recordingDir = root / "replacement"
        device.answer!!(true)
        assertNull(Recording.session)
        device.permission = false
        Recording.start(editor, "denied")
        assertEquals(listOf(RecordingMessage.NO_PERMISSION), editor.messages)
        assertTrue(raw.isEmpty())
        device.permission = true
        device.recordable = false
        Recording.start(editor, "failed")
        assertEquals(RecordingMessage.FAILED, editor.messages.last())
        assertNull(Recording.session)
        assertNull(device.interrupts)
        assertTrue(raw.isEmpty())
    }

    @Test fun stopPlacesAdtsImmediatelyThenMovesWithSamePeaksEvenWhenSavedBeforeConversion() {
        val name = "Session \"1\"\n一"
        val started = device.now()
        Recording.start(editor, name)
        val s = session
        val log = assertNotNull(RecordingLog.read(raw.single { it.name.endsWith(".json") }))
        assertEquals(started, log.startedAt)
        assertEquals(id, log.documentId)
        assertEquals(name, log.name)
        assertEquals(s.rid, log.rid)
        assertTrue(Recording.leftovers(id).isEmpty())
        Recording.saved(id, setOf(s.rid))
        assertTrue(fs.exists(log.file(0)))
        device.advance(500)
        device.level = 1f
        device.advance(520)
        Recording.pause()
        device.advance(2000)
        Recording.stopFor(editor)
        assertNull(Recording.session)
        val item = editor.items.single()
        val original = item.audio
        assertEquals("aac", original.ext)
        assertEquals(editor.recordingDir, original.file.parent)
        assertEquals(name, item.name)
        assertEquals(s.rid, item.rid)
        assertEquals(1020, original.durationMs)
        assertEquals(AudioData.PEAK_BINS, original.peaks.size)
        assertEquals(128, original.peaks.first().toInt() and 255)
        assertEquals(255, original.peaks.last().toInt() and 255)
        assertTrue(Recording.leftovers(id).isEmpty())
        Recording.saved(other.documentId, setOf(s.rid))
        Recording.saved(id, setOf(s.rid + 1))
        assertEquals(2, raw.size)
        Recording.saved(id, setOf(s.rid))
        assertTrue(raw.isEmpty())
        assertTrue(fs.exists(original.file))
        waitForAudio { editor.moves == 1 }
        assertTrue(editor.main)
        assertSame(original.peaks, item.audio.peaks)
        assertEquals("m4a", item.audio.ext)
        assertEquals(editor.recordingDir, item.audio.file.parent)
        assertTrue(item.audio.durationMs in 990..1050)
        assertTrue(fs.exists(item.audio.file))
    }

    @Test fun discardUndoResumesWithoutOverwritingTheFirstRun() {
        Recording.start(editor, "keep")
        device.advance(900)
        val s = session
        val bytes = fs.read(s.log.file(0)) { readByteArray() }
        Recording.discard()
        assertNull(Recording.session)
        assertEquals(listOf(RecordingMessage.DISCARDED), editor.messages)
        device.advance(14_999)
        assertTrue(Recording.leftovers(id).isEmpty())
        Recording.saved(id, setOf(s.rid))
        assertEquals(2, raw.size)
        Recording.restoreDiscarded()
        assertSame(s, session)
        assertTrue(s.paused)
        assertNull(Recording.markFor(editor))
        device.advance(100)
        assertEquals(900L, s.elapsedMs())
        Recording.resume()
        device.advance(1200)
        Recording.stop()
        val item = editor.items.single()
        assertEquals(2100, item.audio.durationMs)
        assertContentEquals(bytes + bytes, fs.read(item.audio.file) { readByteArray() })
        waitForAudio { editor.moves == 1 }
        assertTrue(item.audio.durationMs in 2000..2150)
        Recording.saved(id, setOf(s.rid))
        assertTrue(raw.isEmpty())
    }

    @Test fun discardedSessionExpiresIndependentlyOfAFollowingRecording() {
        Recording.start(editor, "discard")
        val first = session
        Recording.discard()
        Recording.start(editor, "keep")
        val second = session
        assertNotEquals(first.rid, second.rid)
        Recording.restoreDiscarded()
        assertSame(second, session)
        device.advance(14999)
        assertTrue(fs.exists(first.log.file(0)))
        device.advance(1)
        assertFalse(fs.exists(first.log.file(0)))
        assertFalse(fs.exists(first.log.path))
        assertTrue(fs.exists(second.log.file(0)))
        Recording.discard()
        device.advance(15000)
        Recording.restoreDiscarded()
        assertNull(Recording.session)
        assertTrue(raw.isEmpty())
    }

    @Test fun interruptedRecordingWaitsForExplicitResumeAndSurvivesAFailedAttempt() {
        Recording.start(editor, "call")
        device.advance(850)
        device.interrupts!!()
        assertTrue(session.paused)
        assertNull(device.interrupts)
        device.advance(3000)
        assertEquals(850L, session.elapsedMs())
        device.recordable = false
        Recording.resume()
        assertTrue(session.paused)
        assertEquals(RecordingMessage.FAILED, editor.messages.single())
        device.recordable = true
        Recording.resume()
        device.advance(150)
        assertEquals(1000L, session.elapsedMs())
        device.level = null
        device.advance(50)
        assertTrue(session.paused)
        val log = session.log
        Recording.stop()
        val item = editor.items.single()
        assertEquals(1050, item.audio.durationMs)
        assertEquals(fs.metadata(log.file(0)).size!! * 2, fs.metadata(item.audio.file).size)
        waitForAudio { editor.moves == 1 }
        Recording.saved(id, setOf(log.rid))
    }

    @Test fun lowStorageStopsAndPlacesOnlyBelowTheThreshold() {
        device.space = 100L shl 20
        Recording.start(editor, "low")
        device.advance(5000)
        assertFalse(session.paused)
        device.space--
        device.advance(5000)
        assertNull(Recording.session)
        assertEquals(10000, editor.items.single().audio.durationMs)
        assertEquals(listOf(RecordingMessage.LOW_STORAGE), editor.messages)
        assertNull(device.interrupts)
        waitForAudio { editor.moves == 1 }
        Recording.saved(id, setOf(editor.items.single().rid))
    }

    @Test fun failedPlacementCanBeRecoveredOnceOnlyByItsDocument() {
        editor.accept = false
        Recording.start(editor, "recover")
        val log = session.log
        device.advance(1000)
        Recording.stop()
        assertTrue(fs.list(editor.recordingDir).isEmpty())
        assertEquals(RecordingMessage.FAILED, editor.messages.single())
        assertTrue(Recording.leftovers(other.documentId).isEmpty())
        Recording.saved(id, setOf(log.rid))
        val pending = Recording.leftovers(id).single()
        assertEquals(log.startedAt, pending.startedAt)
        assertEquals(log.name, pending.name)
        assertEquals(log.rid, pending.rid)
        assertTrue(pending.durationMs in 1000..1100)
        assertFalse(Recording.recover(other, pending))
        assertFalse(Recording.recover(editor, pending))
        editor.accept = true
        assertTrue(Recording.recover(editor, pending))
        assertFalse(Recording.recover(editor, pending))
        Recording.discard(pending)
        assertTrue(Recording.leftovers(id).isEmpty())
        assertTrue(fs.exists(log.file(0)))
        val item = editor.items.single()
        assertEquals(log.rid, item.rid)
        assertEquals(pending.durationMs, item.audio.durationMs)
        waitForAudio { editor.moves == 1 }
        assertEquals(AudioData.PEAK_BINS, item.audio.peaks.size)
        assertEquals("m4a", item.audio.ext)
        Recording.saved(id, emptySet())
        assertEquals(2, raw.size)
        Recording.saved(id, setOf(log.rid))
        assertTrue(raw.isEmpty())
        assertFalse(Recording.recover(editor, pending))
    }

    private fun journal(rid: Int, placed: Boolean = false, discardAfter: Long? = null): RecordingLog {
        val path = device.directory / "${Uuids.random()}.json"
        val log = RecordingLog(path, id, rid, "crash $rid", device.now(), placed, discardAfter)
        log.write()
        tone(log.file(0))
        return log
    }

    @Test fun relaunchReconcilesOnlyPlacedIdsAndHonorsDiscardDeadline() {
        val saved = journal(1, placed = true)
        val absent = journal(2, placed = true)
        val activeAtCrash = journal(3)
        val discardedAtCrash = journal(4, discardAfter = device.now() + 15000)
        val corrupt = device.directory / "${Uuids.random()}.json"
        fs.write(corrupt) { writeUtf8("{") }
        Recording.saved(id, setOf(1, 3, 4))
        assertFalse(fs.exists(saved.path))
        assertTrue(fs.exists(absent.path))
        assertTrue(fs.exists(activeAtCrash.path))
        assertTrue(fs.exists(discardedAtCrash.path))
        val pending = Recording.leftovers(id)
        assertEquals(setOf(2, 3), pending.map { it.rid }.toSet())
        device.advance(15000)
        for (entry in pending) Recording.discard(entry)
        assertTrue(Recording.leftovers(id).isEmpty())
        assertEquals(listOf(corrupt), raw)
        assertFalse(Recording.recover(editor, pending.first()))
    }

    @Test fun crashRecoverySkipsIncompleteLastFrameAndKeepsOriginalUntilSaved() {
        val log = journal(5)
        val bytes = fs.read(log.file(0)) { readByteArray() }
        fs.write(log.file(0)) { write(bytes); write(bytes, 0, 10) }
        val pending = Recording.leftovers(id).single()
        assertTrue(Recording.recover(editor, pending))
        assertContentEquals(bytes, fs.read(editor.items.single().audio.file) { readByteArray() })
        assertEquals(bytes.size + 10L, fs.metadata(log.file(0)).size)
        waitForAudio { editor.moves == 1 }
        Recording.saved(id, setOf(log.rid))
        assertTrue(raw.isEmpty())
    }

    @Test fun staleOwnerCannotStampPlaceOrTakeTheDelayedConversion() {
        val original = id
        Recording.start(editor, "before")
        device.advance(500)
        editor.documentId = Uuids.random()
        assertNull(Recording.markFor(editor))
        Recording.stop()
        assertTrue(editor.items.isEmpty())
        val pending = Recording.leftovers(original).single()
        editor.documentId = original
        assertTrue(Recording.recover(editor, pending))
        val previous = editor.items.single()
        editor.recordingDir = root / "other"
        // A later job on the serial audio queue is a barrier for the old conversion.
        Recording.start(other, "next")
        device.advance(1000)
        Recording.stop()
        waitForAudio { other.moves == 1 }
        assertEquals(0, editor.moves)
        assertEquals("aac", previous.audio.ext)
        assertEquals(listOf(previous.audio.file), fs.list(previous.audio.file.parent!!))
        Recording.saved(id, setOf(pending.rid))
        Recording.saved(other.documentId, setOf(other.items.single().rid))
    }

    @Test fun failedConversionLeavesTheOriginalAssetAndNoPartialM4a() {
        Recording.start(editor, "keep the raw file")
        device.advance(500)
        Recording.pause()
        val log = session.log
        fs.write(log.file(0)) { writeUtf8("incomplete header") }
        Recording.stop()
        val pill = editor.items.single()
        var done = false
        AudioFiles.peaks(pill.audio) { done = true }
        waitForAudio { done }
        assertEquals(0, editor.moves)
        assertEquals("aac", pill.audio.ext)
        assertEquals(listOf(pill.audio.file), fs.list(editor.recordingDir))
        assertEquals("incomplete header", fs.read(pill.audio.file) { readUtf8() })
        assertTrue(fs.exists(log.file(0)))
        Recording.saved(id, setOf(log.rid))
        assertFalse(fs.exists(log.file(0)))
        assertTrue(fs.exists(pill.audio.file))
    }
}
