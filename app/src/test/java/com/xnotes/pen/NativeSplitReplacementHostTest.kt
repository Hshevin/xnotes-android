package com.xnotes.pen

import android.provider.DocumentsContract
import android.view.MotionEvent
import com.xnotes.core.geometry.Pt
import com.xnotes.splitExitTarget
import com.xnotes.core.tools.Tool
import com.xnotes.ui.*
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[35])
class NativeSplitReplacementHostTest {
    @Test fun toolbarExitClosesFocusedPaneAndKeepsBothTabsInPlace() {
        for (focus in Pane.entries) runParkingScenario { f ->
            f.seed()
            f.seed(f.target)
            withContext(Dispatchers.Main) {
                val app = f.editor
                val pair = requireNotNull(app.prepareNativePairOpen(NativeSplitSource(f.sourceUri), NativeSplitSource(f.targetUri)))
                try { assertTrue(pair.commit()) } finally { pair.close() }
                val second = requireNotNull(app.secondary)
                app.tabs.turn(true)
                app.splitReversed = true
                app.focusPane(focus)
                app.tabs.sync()
                val before = app.tabs.strip
                assertTrue(before.split)
                val target = requireNotNull(app.splitExitTarget(app.active, emptySet()))
                assertEquals(focus, target.pane)
                assertSame(second, app.splitExitTarget(app, setOf(Pane.SECONDARY)))
                app.closePane(target)
                withTimeout(5000) { while (app.inSplit) yield() }
                app.tabs.sync()
                assertFalse(app.inSplit)
                assertNotEquals(focus, app.active.pane)
                assertEquals(before.order, app.tabs.strip.order)
                assertEquals(before.mateOf(requireNotNull(before.current)), app.tabs.strip.current)
                assertTrue(app.tabs.strip.pairs.isEmpty())
            }
        }
    }

    @Test fun retiredMapFilesCanBeSharedButCannotReplaceTheOpenNote()=runParkingScenario {f->
        f.seed();f.seed(f.target)
        val split="""{"format":"xnotes-split","version":2}""".toByteArray()
        val recent=File(f.context.filesDir,"saved-split.json").apply {writeBytes(split)}
        withContext(Dispatchers.Main) {
            f.editor.openAsync(f.sourceUri,"source.xnote")
            val original=f.editor.state.document
            f.targetDisplayName="retired.xmap"
            val mapBytes=f.target.readBytes()
            assertFalse(f.editor.openSingleFromHome(f.targetUri,f.targetDisplayName))
            val unsupported=f.context.getString(com.xnotes.R.string.legacy_map_unsupported)
            assertEquals(unsupported,f.editor.message)
            f.editor.message=null;f.editor.openAsync(f.targetUri)
            assertEquals(unsupported,f.editor.message);assertSame(original,f.editor.state.document)
            fun checkShared(expected:ByteArray) {
                val out=java.io.ByteArrayOutputStream();f.editor.copyFileTo(f.targetUri,out)
                assertArrayEquals(expected,out.toByteArray());assertArrayEquals(expected,f.target.readBytes())
            }
            checkShared(mapBytes)
        }
        assertArrayEquals(split,recent.readBytes());assertEquals(0,f.writeOpens.get());assertEquals(0,f.deletes.get())
    }

    @Test fun aBadSecondFileLeavesTheOriginalNativeModelHistoryAndTextDraftUntouched()=runParkingScenario {f->
        withContext(Dispatchers.IO) {
            f.seed();f.seed(f.target);f.retry.writeText("Deliberately not an XNotes bundle")
        }
        withContext(Dispatchers.Main) {
            f.editor.openAsync(f.sourceUri,"source.xnote");f.stopDebounce()
            assertTrue(f.editor.noteOpen);assertEquals(f.sourceUri,f.editor.visibleDocumentUri)
            f.editor.view.layout(0,0,1000,1000);f.editor.selectTool(Tool.TEXT_BOX)
            parkingPen(f.editor,MotionEvent.ACTION_DOWN,Pt(100.0,100.0))
            parkingPen(f.editor,MotionEvent.ACTION_UP,Pt(100.0,100.0))
            f.editor.typeInOpenBox("Old source text remains an unconfirmed draft")
            f.stopDebounce();assertNotNull(f.editor.controller.activeTextItem())
        }
        val original=withContext(Dispatchers.Main) {f.editor.state.document}
        val history=withContext(Dispatchers.Main) {f.editor.history}
        val undo=withContext(Dispatchers.Main) {history.nextUndo}
        val draft=withContext(Dispatchers.Main) {requireNotNull(f.editor.controller.activeTextItem())}
        val revision=withContext(Dispatchers.Main) {original.bodyRevision}
        val sourceBytes=f.source.readBytes();val firstBytes=f.target.readBytes();val secondBytes=f.retry.readBytes()
        val retryUri=DocumentsContract.buildDocumentUri(f.authority,"retry").toString()
        val opened=withContext(Dispatchers.Main) {
            f.editor.prepareNativePairOpen(NativeSplitSource(f.targetUri),NativeSplitSource(retryUri)) != null
        }
        withContext(Dispatchers.Main) {
            assertFalse("An explicitly opened split with an invalid second file is a failed open",opened)
            assertTrue(f.editor.noteOpen);assertSame(original,f.editor.state.document)
            assertEquals(f.sourceUri,f.editor.visibleDocumentUri);assertSame(history,f.editor.history);assertSame(undo,history.nextUndo)
            assertEquals(revision,original.bodyRevision);assertSame(draft,f.editor.controller.activeTextItem())
            assertEquals("Old source text remains an unconfirmed draft",draft.text)
            assertNull(f.editor.missingDocument);assertFalse(f.editor.inSplit)
        }
        assertArrayEquals("The failed initial reads do not save or blur the old draft",sourceBytes,f.source.readBytes())
        assertArrayEquals(firstBytes,f.target.readBytes());assertArrayEquals(secondBytes,f.retry.readBytes())
        assertEquals(0,f.writes.get());assertEquals(0,f.deletes.get())
    }

}
