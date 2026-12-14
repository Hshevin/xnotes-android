package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Document
import com.xnotes.core.model.Page
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.tools.Tool
import com.xnotes.edit.PageSpace
import com.xnotes.format.DocumentCodec
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.map.NodeShape
import com.xnotes.map.source.*
import com.xnotes.map.ui.MapController
import com.xnotes.pen.pencil.PencilSample
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.ios.IosDocumentIndex
import com.xnotes.storage.lite.LiteKind
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import kotlin.test.*

class MindMapAndSourcesTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "mindmap-ios-${Uuids.random()}"
    private val docs = (root / "Documents").also(fs::createDirectories)
    private val priv = (root / "Private").also(fs::createDirectories)
    private val store = LiteStore(fs, docs, priv, CgImageCodec, CgTextMeasurer)
    private val index = IosDocumentIndex(fs, docs, priv / "doc-index.json")

    @AfterTest fun clean() = fs.deleteRecursively(root)

    @Test fun layerSwitchesKeepOneLiveMeshPerMapPart() {
        assertIs<LiteOpen.Opened>(store.create(docs, "Layers", LiteKind.CANVAS)).session.use { session ->
            val editor = InkEditor(session, SaveWorker.Inline) {}
            val canvas = session.canvas!!
            val map = CanvasMapSession(editor, canvas)
            editor.mapSession = map
            try {
                val base = canvas.layers.activeId
                map.mapEditor.beginRoot(Pt(120.0, 220.0))
                val root = assertNotNull(map.mapEditor.commitDraft("Tree"))
                val part = map.parts.single()
                val mesh = map.meshes.getValue(part)
                val second = canvas.layers.create("other").id
                repeat(24) {
                    editor.panels.selectLayer(if (it % 2 == 0) base else second)
                    assertSame(part, map.parts.single())
                    assertSame(mesh, map.meshes.getValue(part))
                    assertEquals(1, map.meshes.size)
                }
                map.mapEditor.delete(listOf(root))
                assertTrue(map.meshes.isEmpty())
            } finally {
                map.close()
                editor.mapSession = null
            }
        }
    }

    @Test fun canvasMapEditingHandwritingAndCombinedEraserShareEditorHistory() {
        assertIs<LiteOpen.Opened>(store.create(docs, "Brainstorm", LiteKind.CANVAS)).session.use { session ->
            val editor = InkEditor(session, SaveWorker.Inline) {}
            val canvas = session.canvas!!
            val mapSession = CanvasMapSession(editor, canvas)
            editor.mapSession = mapSession
            try {
                // 1. Tap blank canvas in MAP tool creates a draft root; commitTitle makes 1 undo step.
                assertTrue(mapSession.controller.tapBlank(Pt(200.0, 200.0), mapTool = true))
                assertTrue(mapSession.controller.isEditingTitle)
                mapSession.controller.typing("Central Idea")
                mapSession.controller.commitTitle()
                val rootId = assertNotNull(mapSession.controller.selected)
                assertEquals("Central Idea", canvas.map.state.nodes[rootId]?.title)
                assertTrue(editor.canUndo)

                // 2. Draft child cancelled leaves zero trace in history.
                mapSession.controller.commitAndAdd(MapController.HandleKind.CHILD)
                assertTrue(mapSession.controller.isEditingTitle)
                mapSession.controller.cancelTitle()
                assertEquals(1, canvas.map.state.nodes.size)

                // 3. Re-select root, restyle node & build non-inverting outer selection chrome.
                mapSession.controller.select(rootId)
                mapSession.controller.setShape(NodeShape.ELLIPSE)
                mapSession.controller.setFill(Rgba(240, 240, 240))
                val chrome = mapSession.chromeMeshes(Rgba(0, 0, 0))
                assertTrue(chrome.isNotEmpty())
                assertEquals(Rgba(240, 240, 240), canvas.map.state.nodes[rootId]?.style?.fill)

                // 4. Pen stroke starting inside the node box writes into node.ink (not canvas.items).
                val box = assertNotNull(mapSession.controller.shown.rectOf(rootId))
                val space = object : PageSpace {
                    override val zoom = 1.0
                    override fun pageAt(content: Pt) = 0
                    override fun hasPage(page: Int) = page == 0
                    override fun writable(page: Int) = true
                    override fun toPage(page: Int, content: Pt) = content
                    override fun fromPage(page: Int, local: Pt) = local
                }
                editor.select(Tool.PEN)
                fun sample(x: Double, y: Double, t: Double) = PencilSample(x, y, t, 1.0, 1.0, null, false)
                InkGesture(editor, space, false).apply {
                    begin(sample(box.centerX - 15.0, box.centerY, 0.0))
                    finish(listOf(sample(box.centerX + 15.0, box.centerY, 0.02)), false)
                }
                assertTrue(canvas.items.isEmpty(), "handwriting inside a node stays in node.ink")
                assertEquals(1, canvas.map.state.nodes[rootId]?.ink?.strokes?.size)

                // 5. Draw a loose stroke outside the node, then erase across BOTH in a single eraser gesture -> 1 undo step restores both!
                InkGesture(editor, space, false).apply {
                    begin(sample(box.left - 80.0, box.centerY, 0.0))
                    finish(listOf(sample(box.left - 40.0, box.centerY, 0.02)), false)
                }
                assertEquals(1, canvas.items.size)

                val updatedBox = assertNotNull(mapSession.controller.shown.rectOf(rootId))
                val inkArea = assertNotNull(mapSession.metrics.frame(canvas.map.state.nodes.getValue(rootId), true, updatedBox.topLeft).ink)
                val nodeStroke = canvas.map.state.nodes.getValue(rootId).ink.strokes.single()
                val strokeCanvasX = inkArea.left + nodeStroke.bounds().centerX
                val strokeCanvasY = inkArea.top + nodeStroke.bounds().centerY

                editor.select(Tool.ERASER)
                InkGesture(editor, space, false).apply {
                    begin(sample(box.left - 60.0, box.centerY, 0.0))
                    move(listOf(sample(strokeCanvasX, strokeCanvasY, 0.02)), emptyList())
                    finish(listOf(sample(strokeCanvasX, strokeCanvasY, 0.03)), false)
                }
                assertTrue(canvas.items.isEmpty(), "canvas stroke erased")
                assertTrue(canvas.map.state.nodes.getValue(rootId).ink.strokes.isEmpty(), "node stroke erased")

                // Single undo restores BOTH the canvas stroke AND the node stroke!
                editor.replay(undo = true)
                assertEquals(1, canvas.items.size)
                assertEquals(1, canvas.map.state.nodes.getValue(rootId).ink.strokes.size)

                editor.save()
                assertNull(editor.warning)
            } finally {
                mapSession.close()
                editor.mapSession = null
            }
        }
    }

    @Test fun legacyNoteEnablesPageIdsAndSourceTripVerifiesCanvasIdentity() {
        // Write a legacy note without permanent page anchors.
        val legacyPath = docs / "LegacyLecture.xnote"
        val legacyDoc = Document(mutableListOf(Page(595.0, 842.0), Page(595.0, 842.0))).apply {
            hasReferenceAnchors = false
        }
        fs.write(legacyPath) { DocumentCodec(CgImageCodec, CgTextMeasurer).write(legacyDoc, this) }

        assertIs<LiteOpen.Opened>(store.open(legacyPath)).session.use { session ->
            val doc = session.note!!
            assertFalse(doc.hasReferenceAnchors)
            assertEquals(PageLinkOffer.NeedsPageIds, SourceLinks.forPage(doc, doc.pages[1]) { Uuids.random() })
        }

        // Byte-preserving page ID upgrade.
        assertTrue(store.enablePageIds(legacyPath))
        index.record(legacyPath)

        val encodedLink: String
        assertIs<LiteOpen.Opened>(store.open(legacyPath)).session.use { reopened ->
            val doc = reopened.note!!
            assertTrue(doc.hasReferenceAnchors)
            val offer = assertIs<PageLinkOffer.Ready>(SourceLinks.forPage(doc, doc.pages[1]) { Uuids.random() })
            encodedLink = PageLink.encode(offer.ref)
        }

        val parsed = assertNotNull(PageLink.parse(encodedLink) { Uuids.random() })
        val resolved = SourceResolver(index).resolve(parsed)
        val ready = assertIs<SourceStatus.Ready>(resolved)
        assertEquals(2, ready.pageNumber)

        // Create a canvas and verify SourceTrip back-to-map identity check.
        val canvasPath = assertIs<LiteOpen.Opened>(store.create(docs, "CourseMap", LiteKind.CANVAS)).session.use { s ->
            s.path
        }
        index.record(canvasPath)
        val canvasCatalog = assertNotNull(index.read(canvasPath.toString()))

        val trip = SourceTrip()
        val bookmark = MapReturn(
            canvasDocumentId = canvasCatalog.documentId,
            canvasLocation = canvasPath.toString(),
            node = com.xnotes.map.NodeId("n1"),
            viewX = 12.0,
            viewY = 34.0,
            zoom = 1.5,
        )
        trip.leave(bookmark)
        val go = assertIs<ReturnCheck.Go>(trip.back { loc -> index.read(loc)?.documentId })
        assertEquals(bookmark, go.to)

        // Replace file at canvasPath with a different canvas -> ReturnCheck.CanvasGone!
        trip.leave(bookmark)
        fs.delete(canvasPath)
        assertIs<LiteOpen.Opened>(store.create(docs, "CourseMap", LiteKind.CANVAS)).session.close()
        index.record(canvasPath)
        assertEquals(ReturnCheck.CanvasGone, trip.back { loc -> index.read(loc)?.documentId })
    }
}
