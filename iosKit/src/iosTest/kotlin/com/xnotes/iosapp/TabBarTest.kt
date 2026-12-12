@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.xnotes.iosapp.home.HomeHeader
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import okio.Path
import platform.Foundation.NSUserDefaults
import kotlin.test.*

/** Exercise the real Compose tab strip with touch events, including the close button's hit area. */
class TabBarTest {
    private val suite = Uuids.random()
    private val defaults = NSUserDefaults(suiteName = suite)
    private val root = KFiles.tempDirectory() / suite
    private val docs = root / "Documents"
    private val drag = TabDragState()
    private lateinit var scene: ImageComposeScene
    private lateinit var window: WindowWorkspace
    private var ms = 0L

    private fun frame() {
        ms += 20
        scene.render(ms * 1_000_000L).close()
    }

    private suspend fun settle() {
        withTimeout(5000) { while (window.busy) yield() }
        yield()
        frame()
        ms += 300
        yield()
        frame()
    }

    private suspend fun touch(type: PointerEventType, x: Float, y: Float = 24f) {
        scene.sendPointerEvent(type, Offset(x, y), Offset.Zero, ms, PointerType.Touch)
        yield()
        frame()
    }

    private suspend fun tap(x: Float, y: Float = 24f) {
        touch(PointerEventType.Press, x, y)
        touch(PointerEventType.Release, x, y)
        settle()
    }

    private suspend fun hold(x: Float) {
        touch(PointerEventType.Press, x)
        delay(650)
        ms += 650
        frame()
    }

    private fun exercise(width: Int = 900, count: Int = 3, dark: Boolean = false, test: suspend (List<Path>) -> Unit) = runBlocking {
        val fs = KFiles.system
        fs.createDirectories(docs)
        val store = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
        window = WindowWorkspace("tabs", this, IosPreferencesState(defaults), store, defaults, docs,
            DocumentLeases(), SaveWorker.Inline, { null }) {}
        try {
            val files = (1..count).map { index ->
                val doc = assertIs<LiteOpen.Opened>(store.create(docs, "Notebook $index", LiteKind.NOTE))
                assertTrue(window.created(window.focused, doc))
                doc.session.path.also {
                    if (index < count) {
                        window.homeAll()
                        withTimeout(5000) { while (window.busy) yield() }
                    }
                }
            }
            drag.panes = Rect(0f, 100f, width.toFloat(), 640f)
            scene = ImageComposeScene(width, 640, Density(1f), coroutineContext.minusKey(Job)) {
                val palette = ToolbarPalette.forTheme(dark)
                Column(Modifier.fillMaxSize().tabShortcuts(window)) {
                    if (window.showTabs) DocumentTabBar(window, palette, drag, width.dp)
                    else if (!window.hasDocument) CompositionLocalProvider(LocalWorkspace provides window) {
                        HomeHeader(window.focused.home)
                    }
                    Spacer(Modifier.height(52.dp))
                    Box(Modifier.fillMaxSize()) { TabDragOverlay(window, palette, drag) }
                }
            }
            try {
                settle()
                test(files)
            } finally { scene.close() }
        } finally {
            window.close()
            fs.deleteRecursively(root)
            defaults.removePersistentDomainForName(suite)
        }
    }

    @Test fun tappingTitlesSwitchesAndTappingTheCrossOnlyClosesThatTab() = exercise { (a, b, c) ->
        tap(65f)
        assertEquals(a, window.focused.path)
        tap(390f)
        assertEquals(a, window.focused.path)
        assertEquals(listOf(a, c), window.tabs.open.map { it.path })
        assertEquals(b, window.tabs.closed.single().path)
        tap(185f)
        assertEquals(c, window.focused.path)
        assertEquals(listOf(c), window.tabs.open.map { it.path })
        tap(828f)
        assertEquals(a, window.focused.path)
        assertEquals(listOf(c, a), window.tabs.open.map { it.path })
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun aKeyboardShortcutCanReopenTheLastTabFromHome() = exercise(count = 1) { files ->
        tap(185f)
        assertFalse(window.hasDocument)
        assertTrue(window.canReopenTab)
        scene.sendKeyEvent(KeyEvent(Key.T, KeyEventType.KeyDown, isShiftPressed = true))
        settle()
        assertFalse(window.hasDocument)
        scene.sendKeyEvent(KeyEvent(Key.T, KeyEventType.KeyDown, isShiftPressed = true, isMetaPressed = true))
        settle()
        assertEquals(files.single(), window.focused.path)
        assertFalse(window.canReopenTab)
    }

    @Test fun lastTabCanAlsoBeReopenedByTouchInANarrowHomeHeader() = exercise(width = 320, count = 1) { files ->
        tap(185f)
        assertFalse(window.hasDocument)
        tap(190f)
        assertEquals(files.single(), window.focused.path)
        assertFalse(window.canReopenTab)
    }

    @Test fun holdingWithoutDraggingOpensTheMenuAndPlusLeadsToTheFileList() = exercise { (a, _, c) ->
        hold(76f)
        touch(PointerEventType.Release, 76f)
        settle()
        assertEquals(c, window.focused.path)
        tap(120f, 82f) // Open beside
        assertEquals(setOf(a, c), window.panes.map { it.path }.toSet())
        tap(876f)
        assertTrue(window.tray.adding)
        tap(720f, 82f)
        assertFalse(window.hasDocument)
        assertFalse(window.tray.adding)
        assertEquals(3, window.tabs.open.size)
        assertNotNull(window.tabs.strip.mateOf(window.tabs.keyOf(a)!!))
    }

    @Test fun draggingOnTheStripReordersAndDroppingInTheDocumentCreatesAPair() = exercise { (a, b, c) ->
        touch(PointerEventType.Press, 48f)
        touch(PointerEventType.Move, 300f)
        assertEquals(1L, drag.drag?.id)
        touch(PointerEventType.Release, 300f)
        settle()
        assertEquals(listOf(b, a, c), window.tabs.open.map { it.path })
        assertEquals(c, window.focused.path)
        touch(PointerEventType.Press, 250f)
        touch(PointerEventType.Move, 750f, 250f)
        assertEquals(TabDrop.OPEN, drag.drag?.landing?.action)
        touch(PointerEventType.Release, 750f, 250f)
        settle()
        assertEquals(listOf(c, a), window.panes.map { it.path })
        assertNull(drag.drag)
    }

    @Test fun aHeldHalfCanSwapSidesOrLeaveItsPairWithoutClosingTheOtherFile() = exercise(dark = true) { (a, b, c) ->
        touch(PointerEventType.Press, 50f)
        touch(PointerEventType.Move, 720f, 300f)
        touch(PointerEventType.Release, 720f, 300f)
        settle()
        assertEquals(listOf(b, c, a), window.tabs.open.map { it.path })
        val other = window.focused.editor
        hold(460f)
        touch(PointerEventType.Move, 120f, 250f)
        assertEquals(TabDrop.SWAP, drag.drag?.landing?.action)
        touch(PointerEventType.Release, 120f, 250f)
        settle()
        assertEquals(listOf(a, c), window.panes.map { it.path })
        assertSame(other, window.panes.first().editor)
        hold(460f)
        touch(PointerEventType.Move, 12f)
        assertTrue(drag.drag?.detach == true)
        touch(PointerEventType.Release, 12f)
        settle()
        assertEquals(listOf(c, b, a), window.tabs.open.map { it.path })
        assertTrue(window.tabs.strip.pairs.isEmpty())
        assertSame(other, window.panes.single().editor)
    }

    @Test fun narrowStripSwipesScrollWithoutClosingSelectingOrReordering() = exercise(width = 352, count = 5) { files ->
        assertTrue(drag.track!!.localToWindow(Offset.Zero).x < -100f)
        touch(PointerEventType.Press, 140f)
        touch(PointerEventType.Move, 185f)
        touch(PointerEventType.Move, 272f)
        touch(PointerEventType.Move, 320f)
        assertNull(drag.drag)
        ms += 240
        touch(PointerEventType.Move, 320f)
        touch(PointerEventType.Release, 320f)
        settle()
        assertEquals(files.last(), window.focused.path)
        assertEquals(files, window.tabs.open.map { it.path })
        assertEquals(0f, drag.track!!.localToWindow(Offset.Zero).x, 8f)
        tap(32f)
        assertEquals(files.first(), window.focused.path)
    }
}
