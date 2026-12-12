@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import com.xnotes.ai.*
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.TextItem
import com.xnotes.core.model.Stroke
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.Tool
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.pen.pencil.PencilSample
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import kotlin.test.*

class Wave7FeaturesTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "wave7-${Uuids.random()}"
    private val docs = (root / "Documents").also(fs::createDirectories)
    private val priv = (root / "Private").also(fs::createDirectories)
    private val store = LiteStore(fs, docs, priv, CgImageCodec, CgTextMeasurer)
    private val editors = mutableListOf<InkEditor>()

    @AfterTest fun cleanup() {
        editors.forEach { it.releaseOwner() }
        editors.clear()
        fs.deleteRecursively(root)
    }

    private fun openNote(): InkEditor {
        val opened = assertIs<LiteOpen.Opened>(store.create(docs, "Note", LiteKind.NOTE))
        return InkEditor(opened.session, SaveWorker.Inline) {}.also(editors::add)
    }

    private fun openCanvas(): InkEditor {
        val opened = assertIs<LiteOpen.Opened>(store.create(docs, "Canvas", LiteKind.CANVAS))
        return InkEditor(opened.session, SaveWorker.Inline) {}.also(editors::add)
    }

    private fun singlePageSpace(zoomVal: Double = 1.0): InkSpace = object : InkSpace {
        override val origin = Pt.ZERO
        override val zoom = zoomVal
        override fun paper(page: Int) = if (page == 0) Rect(0.0, 0.0, 1200.0, 1600.0) else null
        override fun night(page: Int) = false
        override fun hasPage(page: Int) = page == 0
        override fun writable(page: Int) = page == 0
        override fun pageAt(content: Pt) = if (content.x in 0.0..1200.0 && content.y in 0.0..1600.0) 0 else null
        override fun toPage(page: Int, content: Pt) = content
        override fun fromPage(page: Int, local: Pt) = local
    }

    private fun drawZigZagScribble(editor: InkEditor, space: InkSpace, startX: Double, endX: Double, yCenter: Double) {
        val g = InkGesture(editor, space, pressure = false)
        var t = 1.0
        val pts = mutableListOf<Pt>()
        val passes = 7
        for (p in 0..passes) {
            val x = if (p % 2 == 0) startX else endX
            val y = yCenter + (p - passes / 2.0) * 6.0
            pts.add(Pt(x, y))
        }
        val dense = mutableListOf<Pt>()
        for (i in 0 until pts.lastIndex) {
            val a = pts[i]; val b = pts[i + 1]
            for (k in 0 until 8) {
                val f = k / 8.0
                dense.add(Pt(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f))
            }
        }
        dense.add(pts.last())
        g.begin(PencilSample(dense[0].x, dense[0].y, 0.5, 1.0, t, forcePending = false, estimationIndex = null))
        for (i in 1 until dense.size) {
            t += 0.005
            g.move(listOf(PencilSample(dense[i].x, dense[i].y, 0.5, 1.0, t, forcePending = false, estimationIndex = null)), emptyList())
        }
        g.finish(emptyList(), cancelled = false)
    }

    @Test fun scribbleEraseRemovesStrokeUnderneathAndUndoesCleanly() {
        val editor = openNote()
        val page = editor.session.note!!.pages[0]
        val space = singlePageSpace()

        // Put a vertical stroke right across y=200..300 at x=250.
        val target = Stroke(Tool.PEN, editor.tools.config(Tool.PEN, false))
        for (i in 0..10) target.addSample(Sample(250.0, 200.0 + i * 10.0, 0.5, i * 10.0))
        target.finished = true
        page.items.add(target)
        assertEquals(1, page.items.size)

        // Scribble back and forth horizontally across x=200..300 around y=250.
        editor.tools.setScribbleErase(true)
        editor.select(Tool.PEN)
        drawZigZagScribble(editor, space, 200.0, 300.0, 250.0)
        assertTrue(page.items.isEmpty(), "Scribble over stroke should erase the stroke underneath")

        // Undo restores the erased stroke cleanly.
        editor.replay(undo = true)
        assertEquals(1, page.items.size)
        assertSame(target, page.items.single())

        // With scribbleErase disabled, the same scribble stays as ink.
        editor.tools.setScribbleErase(false)
        drawZigZagScribble(editor, space, 200.0, 300.0, 250.0)
        assertEquals(2, page.items.size)
    }

    @Test fun scribbleEraseWorksOnInfiniteCanvas() {
        val editor = openCanvas()
        val canvas = editor.session.canvas!!
        val space = singlePageSpace()

        val target = Stroke(Tool.PEN, editor.tools.config(Tool.PEN, false))
        for (i in 0..10) target.addSample(Sample(250.0, 200.0 + i * 10.0, 0.5, i * 10.0))
        target.finished = true
        canvas.add(target)
        assertEquals(1, canvas.items.size)

        editor.tools.setScribbleErase(true)
        editor.select(Tool.PEN)
        drawZigZagScribble(editor, space, 200.0, 300.0, 250.0)
        assertTrue(canvas.items.isEmpty(), "Scribble over canvas stroke should erase it")

        editor.replay(undo = true)
        assertEquals(1, canvas.items.size)
    }

    @Test fun pagedTextBoxCreatesEditsAndUndoesCleanly() {
        val editor = openNote()
        val doc = editor.session.note!!
        val images = PageImages(doc, false)
        val surface = TextSurface(editor, singlePageSpace(), images) { false }
        try {
            editor.select(Tool.TEXT_BOX)
            surface.configure()
            assertTrue(surface.start(Pt(240.0, 320.0), tap = true))
            val target = assertIs<ItemText>(surface.target)
            assertEquals(0, target.pageIndex)
            surface.view.insertText("Margin note")
            surface.finishEditing()

            val box = assertIs<TextItem>(doc.pages[0].items.single())
            assertSame(target.item, box); assertTrue(box.autoWidth)
            assertEquals("Margin note", box.text)

            editor.replay(undo = true)
            assertTrue(doc.pages[0].items.isEmpty())
            editor.replay(undo = false)
            assertEquals(1, doc.pages[0].items.size)
        } finally {
            surface.close()
            images.close()
        }
    }

    @Test fun screenshotPlacementRespectsMarginsAndCanvasCoordinates() {
        val paper = Rect(-30.0, -20.0, 300.0, 500.0)
        val source = Rect(160.0, 10.0, 90.0, 100.0)
        assertEquals(Rect(46.0, 10.0, 90.0, 100.0), besideCapture(source, paper))
        assertEquals(Rect(274.0, 10.0, 90.0, 100.0), besideCapture(source, null))
        val large = besideCapture(Rect(-80.0, -40.0, 600.0, 700.0), paper)
        assertTrue(large.left >= paper.left && large.right <= paper.right)
        assertTrue(large.top >= paper.top && large.bottom <= paper.bottom)
    }

    @Test fun toolbarVisibilityMatchesWave7Rules() {
        assertTrue(ToolbarButton.TEXT_BOX.visibleFor(canvas = false, hasPdf = false))
        assertTrue(ToolbarButton.TEXT_BOX.visibleFor(canvas = false, hasPdf = true))
        assertFalse(ToolbarButton.TEXT_BOX.visibleFor(canvas = true, hasPdf = false))

        assertTrue(ToolbarButton.SCREENSHOT.visibleFor(canvas = false, hasPdf = false))
        assertTrue(ToolbarButton.SCREENSHOT.visibleFor(canvas = false, hasPdf = true))
        assertTrue(ToolbarButton.SCREENSHOT.visibleFor(canvas = true, hasPdf = false))
    }

    @Test fun aiControllerManagesProvidersKeysAndSessionsWithoutLeakingKeys() {
        val memKeys = object : AiKeyStore {
            private val map = mutableMapOf<String, String>()
            override fun get(providerId: String) = map[providerId]
            override fun set(providerId: String, apiKey: String) { map[providerId] = apiKey }
            override fun delete(providerId: String) { map.remove(providerId) }
        }
        val aiDir = root / "ai-test"
        val aiStore = IosAiStore(fs, aiDir, memKeys, searchKeys = TestAiSecrets())
        val ctrl = AiController(aiStore, IosAiClient(), dispatchMain = { it() })

        val pane = ctrl.Chat()
        assertNull(ctrl.settings.activeProvider())
        assertFalse(pane.send("Hello"))
        assertNotNull(pane.liveError)

        val preset = AiProviderPresets.presets().first()
        ctrl.saveProvider(preset, "sk-test-secret-12345")
        assertEquals(preset.id, ctrl.settings.activeProvider()?.id)
        assertEquals("sk-test-secret-12345", ctrl.keyFor(preset.id))

        val configText = fs.read(aiDir / "config.json") { readUtf8() }
        assertFalse("sk-test-secret-12345" in configText, "API key must never be stored in plaintext config.json")

        val s1 = pane.newSession()
        val s2 = pane.newSession()
        assertNotEquals(s1.id, s2.id)
        assertEquals(s2.id, pane.activeSessionId)
        assertTrue(ctrl.sessions.isEmpty())
        assertTrue(aiStore.loadSessions().isEmpty())

        ctrl.setThinkingEffort("high")
        assertEquals("high", aiStore.loadSettings().thinkingEffort)

        ctrl.deleteProvider(preset.id)
        assertNull(ctrl.settings.activeProvider())
        assertEquals("", ctrl.keyFor(preset.id))
    }

    @Test fun aiControllerExportsImportsAndClearsConfigSafely() {
        val memKeys = object : AiKeyStore {
            private val map = mutableMapOf<String, String>()
            override fun get(providerId: String) = map[providerId]
            override fun set(providerId: String, apiKey: String) { map[providerId] = apiKey }
            override fun delete(providerId: String) { map.remove(providerId) }
        }
        val aiDir = root / "ai-config-io"
        val aiStore = IosAiStore(fs, aiDir, memKeys, searchKeys = TestAiSecrets())
        val ctrl = AiController(aiStore, IosAiClient(), dispatchMain = { it() })

        val openai = AiProviderPresets.presets().first { it.id == "preset-openai" }
        ctrl.saveProvider(openai, "sk-keep-me-secret")
        ctrl.updateSettings { it.copy(maxTokens = 8192, systemPrompt = "Be concise.") }

        val redactedJson = ctrl.exportConfigJson(includeKeys = false)
        assertFalse("sk-keep-me-secret" in redactedJson)
        assertTrue(IosAiConfigFile.REDACTED_KEY in redactedJson)

        val revealedJson = ctrl.exportConfigJson(includeKeys = true)
        assertTrue("sk-keep-me-secret" in revealedJson)

        // Applying redacted JSON back preserves saved key on same host
        val reapplied = ctrl.applyConfigJson(redactedJson, IosAiConfigFile.ImportMode.REPLACE)
        assertTrue(reapplied.isSuccess)
        assertEquals("sk-keep-me-secret", ctrl.keyFor(openai.id))
        assertEquals(8192, ctrl.settings.maxTokens)
        assertEquals("Be concise.", ctrl.settings.systemPrompt)

        // Humanize HTTP errors
        assertTrue(ctrl.humanizeError(401, "raw").isNotBlank())
        assertTrue(ctrl.humanizeError(404, "raw").isNotBlank())
        assertTrue(ctrl.humanizeError(429, "raw").isNotBlank())
        assertTrue(ctrl.humanizeError(503, "raw").isNotBlank())

        // Clearing wipes providers and keys
        ctrl.clearAllSettings()
        assertTrue(ctrl.settings.providers.isEmpty())
        assertEquals("", ctrl.keyFor(openai.id))
    }

    @Test fun pageEraserTracksPerPageDirtyAndAutoReturnRestoresPen() {
        val editor = openNote()
        val page = editor.session.note!!.pages[0]
        val space = singlePageSpace()

        val target = Stroke(Tool.PEN, editor.tools.config(Tool.PEN, false))
        for (i in 0..10) target.addSample(Sample(250.0, 200.0 + i * 10.0, 0.5, i * 10.0))
        target.finished = true
        page.items.add(target)

        val invalidatedPages = mutableListOf<Int>()
        var fullInvalidations = 0
        editor.invalidatePage = { invalidatedPages.add(it) }
        editor.invalidate = { fullInvalidations++ }

        editor.select(Tool.PEN)
        editor.tools.setEraserAutoReturn(true)
        editor.select(Tool.ERASER)
        val g = InkGesture(editor, space, pressure = false)
        g.begin(PencilSample(250.0, 250.0, 0.5, 1.0, 1.0, forcePending = false, estimationIndex = null))
        g.finish(emptyList(), cancelled = false)

        assertTrue(page.items.isEmpty())
        assertTrue(0 in invalidatedPages, "Erasing on page 0 must invalidate only page 0")
        assertEquals(0, fullInvalidations, "Erasing on a paged doc must never trigger full-screen invalidation")
        assertEquals(Tool.PEN, editor.tool, "eraserAutoReturn should return to PEN after erasing")
    }

    @Test fun revealAndHideAllTapesUpdatesAllTapesOnCurrentPage() {
        val editor = openNote()
        val page = editor.session.note!!.pages[0]
        val t1 = com.xnotes.core.model.TapeItem(
            com.xnotes.core.model.TapeShape(com.xnotes.core.model.TapeMode.STRAIGHT, listOf(Pt(100.0, 100.0), Pt(200.0, 100.0)), 20.0),
            com.xnotes.core.model.Rgba(0, 0, 0),
            com.xnotes.core.model.TapePattern.SOLID,
        )
        val t2 = com.xnotes.core.model.TapeItem(
            com.xnotes.core.model.TapeShape(com.xnotes.core.model.TapeMode.STRAIGHT, listOf(Pt(100.0, 200.0), Pt(200.0, 200.0)), 20.0),
            com.xnotes.core.model.Rgba(0, 0, 0),
            com.xnotes.core.model.TapePattern.SOLID,
        )
        page.items.addAll(listOf(t1, t2))

        editor.revealAllTapes(peel = true)
        assertTrue(t1.peeled && t2.peeled)
        editor.revealAllTapes(peel = false)
        assertFalse(t1.peeled || t2.peeled)
    }
}
