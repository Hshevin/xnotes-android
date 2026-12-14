package com.xnotes.platform

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.xnotes.core.geometry.Pt
import com.xnotes.core.infinite.CanvasPdfLayout
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.Rgba
import com.xnotes.map.EditorFixture
import com.xnotes.map.pen
import com.xnotes.map.ui.MapPaint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CanvasPdfExportTest {
    @Test fun mapOnlyCanvasWritesVectorPathsAndFitsItsVisibleBranch() {
        val f = EditorFixture()
        val root = f.root("Root", Pt(-7100.0, 4300.0))
        f.child(root, "Branch")
        val doc = InfiniteDocument().apply { map = f.model }
        val out = ByteArrayOutputStream()
        val counts = mutableListOf<Int>()
        CanvasPdfExporter.export(RuntimeEnvironment.getApplication(), doc, out, Rgba(255, 255, 255),
            onProgress = { done, _ -> counts += done })
        assertEquals(listOf(0, 1, 2, 3), counts)
        val parts = MapPaint(doc, AndroidTextMeasurer()).parts
        val layout = CanvasPdfLayout.of(parts.map { it.paintBounds() }.reduce { a, b -> a.union(b) }, doc.dpi)
        PDDocument.load(out.toByteArray()).use { pdf ->
            val page = pdf.getPage(0)
            assertEquals(layout.widthPoints, page.mediaBox.width.toDouble(), 0.01)
            assertEquals(layout.heightPoints, page.mediaBox.height.toDouble(), 0.01)
            val parser = PDFStreamParser(page)
            parser.parse()
            assertTrue(parser.tokens.filterIsInstance<Operator>().count { it.name == "m" } >= 3)
        }
    }

    @Test fun neonInkInsideADistantNodeKeepsItsGlowWithoutRasterizingTheNode() {
        val f = EditorFixture()
        val root = f.root("glow", Pt(-7100.0, 4300.0))
        val stroke = pen(-7080.0 to 4320.0, -7040.0 to 4330.0)
        stroke.config = stroke.config.copy(neon = true)
        assertTrue(f.editor.addInk(root, stroke))
        val doc = InfiniteDocument().apply { map = f.model }
        val out = ByteArrayOutputStream()
        CanvasPdfExporter.export(RuntimeEnvironment.getApplication(), doc, out, Rgba(255, 255, 255))
        PDDocument.load(out.toByteArray()).use { pdf ->
            val page = pdf.getPage(0)
            val resources = page.resources
            val images = resources.xObjectNames.map { resources.getXObject(it) }.filterIsInstance<PDImageXObject>()
            assertEquals(1, images.size)
            val parser = PDFStreamParser(page)
            parser.parse()
            val ops = parser.tokens.filterIsInstance<Operator>()
            assertTrue(ops.any { it.name == "m" })
        }
    }
}
