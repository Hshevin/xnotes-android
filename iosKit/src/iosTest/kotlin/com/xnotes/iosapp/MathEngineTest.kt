package com.xnotes.iosapp

import com.xnotes.core.model.*
import com.xnotes.core.geometry.Pt
import com.xnotes.core.pal.FontSpec
import com.xnotes.core.text.*
import com.xnotes.iosapp.math.installMath
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.nativelibs.Pdfium
import com.xnotes.platform.ios.*
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import kotlin.test.*

class MathEngineTest {
    private val fraction = """\frac{x+1}{y-2}"""
    private val cases = listOf(fraction, """\sqrt{a^2+b^2}""", """\sum_{i=1}^{n} i""",
        """\begin{pmatrix}a&b\\c&d\end{pmatrix}""")
    private val size = 16.0

    @BeforeTest fun start() = installMath()
    @AfterTest fun stop() { CgMath.engine = null }

    private fun pixels(latex: String, display: Boolean, source: Boolean = false, night: Boolean = false): ByteArray {
        val surface = CgSurfaceFactory.create(480, 240)
        return try {
            surface.fill(Rgba(0, 0, 0, 0))
            surface.withRenderer(night) { renderer ->
                if (source) renderer.drawTextRun(latex, 10.0, 120.0, FontSpec(size), black)
                else assertTrue(renderer.drawMath(latex, 10.0, 120.0, size, black, display))
            }
            surface.premultipliedRgba()
        } finally { surface.recycle() }
    }

    @Test fun typesetPixelsFitTheMeasuredBoxAndDifferFromSource() {
        val engine = assertNotNull(CgTextMeasurer.math)
        for (latex in cases) for (display in listOf(false, true)) {
            val box = assertNotNull(engine.measure(latex, size, display), latex)
            assertTrue(box.width > 0 && box.ascent > 0 && box.height > 0, latex)
            val ink = pixels(latex, display)
            assertFalse(ink.contentEquals(pixels(latex, display, source = true)), latex)
            val marked = (0 until ink.size / 4).filter { ink[4 * it + 3] != 0.toByte() }
            assertTrue(marked.isNotEmpty(), latex)
            assertTrue(marked.all { it % 480 <= 11 + box.width && it / 480 >= 119 - box.ascent &&
                it / 480 <= 121 + box.descent }, latex)
        }
    }

    @Test fun pageFlowMeasuresBothFormsAndBlackBecomesWhiteOnDarkThumbnails() {
        val doc = Document(mutableListOf(Page(720.0, 720.0)))
        for (display in listOf(false, true)) doc.flow.paragraphs += Paragraph(mutableListOf(
            Run(fraction, CharStyle(math = true, mathDisplay = display, color = black, sizePt = size))))
        PageImages(doc, dark = true, thumbnail = true).use { pages ->
            val lines = pages.flow(true).pages.single().lines
            assertEquals(2, lines.size)
            for ((index, line) in lines.withIndex()) {
                val segment = line.segs.single()
                assertTrue(segment.math)
                assertEquals(CgMath.engine!!.measure(fraction, size, index == 1), segment.box)
            }
            assertTrue(lines.last().segs.single().x > lines.first().segs.single().x)
            val image = pages.page(0, 360).bitmap()
            val data = IntArray(image.width * image.height)
            image.readPixels(data)
            assertTrue(data.any { Rgba.fromArgb(it).r > 140 })
            assertTrue(data.count { it == black.toArgb() } > data.size / 2)
        }
        val night = pixels(fraction, false, night = true)
        assertTrue(night.indices.step(4).any { night[it].toInt() and 255 > 200 })
    }

    @Test fun refusedOrMalformedInputCanStillBeDrawnAndTheNextLayoutSucceeds() {
        assertNull(CgMath.engine!!.measure(" ", size))
        for (bad in listOf(" ", """\frac{""", """\begin{matrix}x&""", """\notacommand{""")) {
            CgMath.engine!!.measure(bad, size)
            pixels(bad, false)
        }
        assertNotNull(CgMath.engine!!.measure(fraction, size))
        CgMath.engine = null
        assertContentEquals(pixels(fraction, false, source = true), pixels(fraction, false))
    }

    @Test fun textBoxesUseTheSameLayoutAndDistinguishRefusalFromAnAbsentEngine() {
        fun line(text: String): PlacedLine {
            val flow = TextFlow()
            flow.paragraphs += Paragraph(mutableListOf(Run(text, CharStyle(math = true, sizePt = size))))
            return TextItem(Pt.ZERO, 600.0, false, flow, CgTextMeasurer).content.frame.pages.first().lines.single()
        }
        assertEquals(CgMath.engine!!.measure(fraction, size), line(fraction).segs.single().box)
        assertEquals(MathShow.ERROR, line(" ").decos.single().math)
        CgMath.engine = null
        assertEquals(MathShow.SOURCE, line(fraction).decos.single().math)
    }

    @Test fun multipleWorkersShareTheTypesetter() = runBlocking {
        val expected = cases.map { pixels(it, true) }
        val jobs = List(4) { job -> async(Dispatchers.Default) {
            for (index in cases.indices) {
                val n = (index + job) % cases.size
                assertNotNull(CgMath.engine!!.measure(cases[n], size, true))
                assertContentEquals(expected[n], pixels(cases[n], true))
            }
        } }
        while (jobs.any { !it.isCompleted }) MainWork.serve()
        jobs.awaitAll()
        Unit
    }

    @Test fun mainThreadDoesAWorkersSettingWhileItWaitsForItsLock() = runBlocking {
        val lock = platform.Foundation.NSRecursiveLock()
        val held = CompletableDeferred<Unit>()
        val worker = async(Dispatchers.Default) {
            lock.lock()
            try { held.complete(Unit); CgMath.engine!!.measure("""\frac{q}{9}""", 21.5, true) } finally { lock.unlock() }
        }
        held.await()
        MainWork.take(lock)
        lock.unlock()
        assertNotNull(worker.await())
        Unit
    }

    @Test fun pdfReopensWithFormulaInkInItsOwnColor() {
        val fs = KFiles.system
        val root = KFiles.tempDirectory() / Uuids.random()
        val docs = (root / "Documents").also(fs::createDirectories)
        try {
            val store = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
            val out = root / "math.pdf"
            assertIs<LiteOpen.Opened>(store.create(docs, "Math", LiteKind.NOTE)).session.use { session ->
                val doc = session.note!!
                doc.pages.clear()
                doc.pages += Page(500.0, 500.0)
                doc.flow.paragraphs += Paragraph(mutableListOf(Run(fraction, CharStyle(
                    color = Rgba(225, 0, 0), sizePt = size, math = true, mathDisplay = true))))
                assertTrue(PdfExport.export(session, out))
            }
            assertNotNull(Pdfium.openFile(out.toString())).use { pdf ->
                val pixels = pdf.render(0, 1000, 1000)
                val colored = pixels.indices.filter { i -> Rgba.fromArgb(pixels[i]).let { it.r > 140 && it.g < 80 } }
                assertTrue(colored.isNotEmpty())
                val expectedWidth = CgMath.engine!!.measure(fraction, size, true)!!.width * 2
                assertTrue(colored.maxOf { it % 1000 } - colored.minOf { it % 1000 } <= expectedWidth + 2)
            }
        } finally { fs.deleteRecursively(root) }
    }
}
