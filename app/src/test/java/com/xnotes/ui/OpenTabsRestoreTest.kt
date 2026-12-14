package com.xnotes.ui

import com.xnotes.pen.runParkingScenario
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class OpenTabsRestoreTest {

    @Test
    fun restoreOpenReopensLastActiveTabAfterLeavingToHomeAndPersistsAcrossRestart() = runParkingScenario { f ->
        f.seed(f.source)
        f.seed(f.target)
        val openedOnly = mutableListOf<String>()
        val openedPairs = mutableListOf<Pair<String, String>>()
        var resumed = 0
        withContext(Dispatchers.Main) {
            val editor = f.editor
            val tabs = editor.tabs
            tabs.host = object : OpenTabs.Host {
                override fun openOnly(uri: String) { openedOnly += uri }
                override fun openPair(first: String, second: String) { openedPairs += first to second }
                override fun closePane(pane: Editor) {}
                override fun showHome() {}
                override fun resumeShown() { resumed++ }
            }
            tabs.turn(true)

            editor.openAsync(f.sourceUri, "source.xnote")
            tabs.sync()
            editor.openAsync(f.targetUri, "target.xnote")
            tabs.sync()
            assertEquals(2, tabs.openCount)

            // When panes are still live (parked behind mainMenu), restoreOpen resumes without reopening.
            assertTrue(tabs.restoreOpen())
            assertEquals(1, resumed)
            assertTrue(openedOnly.isEmpty())

            editor.goHome()
        }
        withTimeout(5000) { while (withContext(Dispatchers.Main) { f.editor.noteOpen }) delay(10) }
        withContext(Dispatchers.Main) {
            val editor = f.editor
            val tabs = editor.tabs
            // Returning to Home clears shown panes but preserves the tab strip and last active tab.
            tabs.sync()
            assertEquals(2, tabs.openCount)
            assertTrue(tabs.strip.shown.isEmpty())

            assertTrue(tabs.restoreOpen())
            assertEquals(listOf(f.targetUri), openedOnly)
            assertTrue(openedPairs.isEmpty())

            // persistPresentationSettings (onPause) persists both tabs and the last active target.
            editor.persistPresentationSettings()
            val fresh = OpenTabs(editor).apply {
                turn(true)
                restore()
            }
            assertEquals(2, fresh.openCount)
            val freshOpened = mutableListOf<String>()
            fresh.host = object : OpenTabs.Host {
                override fun openOnly(uri: String) { freshOpened += uri }
                override fun openPair(first: String, second: String) {}
                override fun closePane(pane: Editor) {}
                override fun showHome() {}
            }
            assertTrue(fresh.restoreOpen())
            assertEquals(listOf(f.targetUri), freshOpened)

            // Deleting the last active tab falls back to the remaining tab.
            fresh.deleted { it == f.targetUri }
            assertEquals(1, fresh.openCount)
            freshOpened.clear()
            assertTrue(fresh.restoreOpen())
            assertEquals(listOf(f.sourceUri), freshOpened)

            // Disabling tabs clears restore availability.
            fresh.turn(false)
            assertEquals(0, fresh.openCount)
            assertFalse(fresh.restoreOpen())
        }
    }

    @Test
    fun openBatchAddsRemainingFilesAfterActiveTabPreservingExistingTabs() = runParkingScenario { f ->
        f.seed(f.source)
        f.seed(f.target)
        val thirdUri = "content://library/third"
        val fourthUri = "content://library/fourth"
        withContext(Dispatchers.Main) {
            val editor = f.editor
            val tabs = editor.tabs
            tabs.turn(true)

            editor.openAsync(f.sourceUri, "source.xnote")
            tabs.sync()
            assertEquals(1, tabs.openCount)
            tabs.toggleHidden()
            assertTrue(tabs.hidden)

            // Open target as the active document, then register the rest of a multi-file batch.
            editor.openAsync(f.targetUri, "target.xnote")
            tabs.openBatch(
                listOf(
                    f.targetUri to "target.xnote",
                    thirdUri to "third.xnote",
                    f.sourceUri to "source.xnote",
                    fourthUri to "fourth.xcanvas",
                ),
            )
            assertFalse(tabs.hidden)
            assertEquals(4, tabs.openCount)
            assertEquals(
                listOf(f.sourceUri, f.targetUri, thirdUri, fourthUri),
                tabs.strip.order.map { tabs[it]?.uri },
            )
            assertEquals(f.targetUri, tabs[tabs.strip.a!!]?.uri)
            assertEquals(null, tabs.strip.b)

            // Subsequent sync preserves the newly added hidden tabs.
            tabs.sync()
            assertEquals(
                listOf(f.sourceUri, f.targetUri, thirdUri, fourthUri),
                tabs.strip.order.map { tabs[it]?.uri },
            )
        }
    }

    @Test
    fun goHomeAllFromSplitClosesBothPanesAndPreservesSplitPairForTabRestore() = runParkingScenario { f ->
        f.seed(f.source)
        f.seed(f.target)
        val openedPairs = mutableListOf<Pair<String, String>>()
        var done = false
        withContext(Dispatchers.Main) {
            val editor = f.editor
            val tabs = editor.tabs
            tabs.host = object : OpenTabs.Host {
                override fun openOnly(uri: String) {}
                override fun openPair(first: String, second: String) { openedPairs += first to second }
                override fun closePane(pane: Editor) {}
                override fun showHome() {}
            }
            tabs.turn(true)

            editor.openAsync(f.sourceUri, "source.xnote")
            editor.secondaryPane().openAsync(f.targetUri, "target.xnote")
            tabs.sync()
            assertTrue(editor.inSplit)
            assertEquals(2, tabs.openCount)
            assertTrue(tabs.strip.split)

            editor.goHomeAll {
                done = true
                tabs.sync()
            }
        }
        withTimeout(5000) { while (!done) delay(10) }
        withContext(Dispatchers.Main) {
            val editor = f.editor
            val tabs = editor.tabs
            assertTrue(editor.openPanes.isEmpty())
            assertFalse(editor.inSplit)
            assertTrue(tabs.strip.shown.isEmpty())
            assertEquals(2, tabs.openCount)
            assertEquals(1, tabs.strip.pairs.size)

            assertTrue(tabs.restoreOpen())
            assertEquals(listOf(f.sourceUri to f.targetUri), openedPairs)
        }
    }
}
