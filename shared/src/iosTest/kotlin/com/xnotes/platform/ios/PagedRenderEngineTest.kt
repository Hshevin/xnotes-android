@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.platform.ios

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Rgba
import com.xnotes.format.MiniPdf
import com.xnotes.nativelibs.Pdfium
import kotlin.math.abs
import kotlin.test.*

class PagedRenderEngineTest {

    private fun testPdfBytes(): ByteArray = MiniPdf.Writer().run {
        put("%PDF-1.7\n")
        obj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        obj(2, "<< /Type /Pages /Count 2 /Kids [3 0 R 4 0 R] >>")
        obj(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 5 0 R >>")
        obj(4, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 6 0 R >>")
        // Page 0: red in top-left (PDF y=50..100), blue in bottom-right (PDF y=0..50), white elsewhere.
        stream(5, "", "1 0 0 rg 0 50 50 50 re f 0 0 1 rg 50 0 50 50 re f".encodeToByteArray())
        // Page 1: solid black.
        stream(6, "", "0 0 0 rg 0 0 100 100 re f".encodeToByteArray())
        val xref = table(7)
        put("trailer\n<< /Size 7 /Root 1 0 R >>\n")
        end(xref)
        out.toByteArray()
    }

    @Test
    fun keepImagesPreservesOnlyTheTurnedFormImageOnThePageAndClippedTiles() {
        val bytes = MiniPdf.Writer().run {
            put("%PDF-1.7\n")
            obj(1, "<< /Type /Catalog /Pages 2 0 R >>")
            obj(2, "<< /Type /Pages /Count 1 /Kids [3 0 R] >>")
            obj(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 80 40] /Rotate 90 /Contents 4 0 R " +
                "/Resources << /XObject << /Form 5 0 R >> >> >>")
            stream(4, "", "q 1 0 0 1 10 5 cm /Form Do Q".encodeToByteArray())
            stream(5, "/Type /XObject /Subtype /Form /BBox [0 0 20 10] /Resources << /XObject << /Pic 6 0 R >> >>",
                "q 20 0 0 10 0 0 cm /Pic Do Q".encodeToByteArray())
            stream(6, "/Type /XObject /Subtype /Image /Width 1 /Height 1 /ColorSpace /DeviceRGB /BitsPerComponent 8",
                byteArrayOf(100, 40, 10))
            val xref = table(7)
            put("trailer\n<< /Size 7 /Root 1 0 R >>\n")
            end(xref)
            out.toByteArray()
        }
        assertNotNull(Pdfium.open(bytes)).use { pdf ->
            assertContentEquals(floatArrayOf(5f, 10f, 15f, 30f), pdf.imageRects(0))
            assertContentEquals(floatArrayOf(50f, 5f, 70f, 15f), pdf.imageRects(0, 1))
            PagedPdfRasterCache().use { cache ->
                val keep = IosPdfColorFilter(invert = 100)
                val all = keep.copy(keepImages = false)
                val raw = cache.baseSurface(pdf, 0, 1, 160, 80)
                val filtered = cache.baseSurface(pdf, 0, 1, 160, 80, all)
                assertFalse(cache.hasBase(0, 1, 160, 80, keep))
                val mixed = cache.baseSurface(pdf, 0, 1, 160, 80, keep)
                assertEquals(Rgba(100, 40, 10), raw.pixel(120, 20))
                assertEquals(Rgba(155, 215, 245), filtered.pixel(120, 20))
                assertEquals(Rgba(0, 0, 0), mixed.pixel(90, 20))
                for (y in 0 until 80) for (x in 0 until 160) {
                    val expected = if (x in 100 until 140 && y in 10 until 30) raw else filtered
                    assertEquals(expected.pixel(x, y), mixed.pixel(x, y))
                }
                val tile = cache.regionSurface(pdf, 0, 1, 160, 80, 110, 18, 40, 20, keep)
                assertFalse(cache.hasRegion(0, 1, 160, 80, 110, 18, 40, 20, all))
                for (y in 0 until 20) for (x in 0 until 40) {
                    assertEquals(mixed.pixel(x + 110, y + 18), tile.pixel(x, y))
                }
            }
        }
    }

    @Test
    fun colorFilterIdentityLeavesPixelsUntouched() {
        assertTrue(IosPdfColorFilter.NONE.isIdentity)
        assertFalse(IosPdfColorFilter.NONE.lightensBlack)
        // Alpha on multiply/screen blend colours is ignored for identity check.
        assertTrue(IosPdfColorFilter(multiply = Rgba(255, 255, 255, 0), screen = Rgba(0, 0, 0, 128)).isIdentity)

        val original = intArrayOf(
            Rgba(0, 0, 0, 255).toArgb(),
            Rgba(255, 255, 255, 255).toArgb(),
            Rgba(12, 134, 210, 77).toArgb(),
            Rgba(200, 100, 50, 0).toArgb(),
        )
        val pixels = original.copyOf()
        IosPdfColorFilter.NONE.applyToArgbPixels(pixels)
        assertContentEquals(original, pixels)
    }

    @Test
    fun darkInvertLightensBlackDarkensWhiteAndPreservesAlpha() {
        val filter = IosPdfColorFilter.DARK_INVERT
        assertFalse(filter.isIdentity)
        assertTrue(filter.lightensBlack)

        val pixels = intArrayOf(
            Rgba(0, 0, 0, 255).toArgb(),
            Rgba(255, 255, 255, 255).toArgb(),
            Rgba(0, 0, 0, 0x80).toArgb(),
            Rgba(255, 255, 255, 0x33).toArgb(),
        )
        filter.applyToArgbPixels(pixels)

        val blackOut = Rgba.fromArgb(pixels[0])
        val whiteOut = Rgba.fromArgb(pixels[1])
        val semiBlack = Rgba.fromArgb(pixels[2])
        val semiWhite = Rgba.fromArgb(pixels[3])

        assertTrue(blackOut.r > 220 && blackOut.g > 220 && blackOut.b > 220, "black should become light: $blackOut")
        assertTrue(whiteOut.r < 30 && whiteOut.g < 30 && whiteOut.b < 30, "white should become dark: $whiteOut")
        assertEquals(255, blackOut.a)
        assertEquals(255, whiteOut.a)
        assertEquals(0x80, semiBlack.a)
        assertEquals(0x33, semiWhite.a)
        assertEquals(blackOut.r, semiBlack.r)
        assertEquals(whiteOut.r, semiWhite.r)
    }

    @Test
    fun sepiaWarmWarmsNeutralGreyAndDoesNotLightenBlack() {
        val filter = IosPdfColorFilter.SEPIA_WARM
        assertFalse(filter.isIdentity)
        assertFalse(filter.lightensBlack)

        val pixels = intArrayOf(
            Rgba(0, 0, 0, 255).toArgb(),
            Rgba(128, 128, 128, 0xA5).toArgb(),
        )
        filter.applyToArgbPixels(pixels)

        val blackOut = Rgba.fromArgb(pixels[0])
        val greyOut = Rgba.fromArgb(pixels[1])
        assertEquals(Rgba(0, 0, 0, 255), blackOut)
        assertEquals(0xA5, greyOut.a)
        assertTrue(greyOut.r > greyOut.g && greyOut.g > greyOut.b, "sepia should warm neutral grey: $greyOut")
    }

    @Test
    fun multiplyAndScreenBlendFiltersMatchAffineSemantics() {
        val multiply = IosPdfColorFilter(multiply = Rgba(255, 128, 0))
        assertFalse(multiply.isIdentity)
        assertFalse(multiply.lightensBlack)
        val mulPx = intArrayOf(Rgba(255, 255, 255, 0xCC).toArgb(), Rgba(0, 0, 0, 0xCC).toArgb())
        multiply.applyToArgbPixels(mulPx)
        val mulWhite = Rgba.fromArgb(mulPx[0])
        assertEquals(Rgba(255, 128, 0, 0xCC), mulWhite)
        assertEquals(Rgba(0, 0, 0, 0xCC), Rgba.fromArgb(mulPx[1]))

        val screen = IosPdfColorFilter(screen = Rgba(200, 180, 160))
        assertFalse(screen.isIdentity)
        assertTrue(screen.lightensBlack)
        val scrPx = intArrayOf(Rgba(0, 0, 0, 0x99).toArgb(), Rgba(255, 255, 255, 0x99).toArgb())
        screen.applyToArgbPixels(scrPx)
        assertEquals(Rgba(200, 180, 160, 0x99), Rgba.fromArgb(scrPx[0]))
        assertEquals(Rgba(255, 255, 255, 0x99), Rgba.fromArgb(scrPx[1]))
    }

    @Test
    fun computeSharpTileNormalIntersectionAndMarginExpansion() {
        val cover = Rect(0.0, 0.0, 1000.0, 1000.0)
        val visible = Rect(200.0, 300.0, 100.0, 200.0)
        val spec = assertNotNull(computeSharpTile(cover, visible, zoomScale = 2.0, screenScale = 2.0, maxTilePx = 2048, marginFraction = 0.2))

        // padX = 20, padY = 40 -> x: 180..320 (w=140), y: 260..540 (h=280)
        assertEquals(Rect(180.0, 260.0, 140.0, 280.0), spec.clipRect)
        assertEquals(4.0, spec.scale, 1e-9)
        assertEquals(560, spec.pixelWidth)
        assertEquals(1120, spec.pixelHeight)
    }

    @Test
    fun computeSharpTileClipsToPageCoverAndReturnsNullWhenDisjoint() {
        val cover = Rect(10.0, 20.0, 100.0, 80.0) // x: 10..110, y: 20..100
        val nearEdge = Rect(0.0, 10.0, 50.0, 50.0) // expanded by 0.2 -> x: -10..60, y: 0..70
        val spec = assertNotNull(computeSharpTile(cover, nearEdge, zoomScale = 1.0, screenScale = 2.0))
        assertEquals(Rect(10.0, 20.0, 50.0, 50.0), spec.clipRect)
        assertEquals(100, spec.pixelWidth)
        assertEquals(100, spec.pixelHeight)
        assertEquals(2.0, spec.scale, 1e-9)

        // Far outside pageCover even after margin expansion
        assertNull(computeSharpTile(cover, Rect(500.0, 500.0, 50.0, 50.0), zoomScale = 2.0, screenScale = 2.0))
        // Empty visible rect
        assertNull(computeSharpTile(cover, Rect(20.0, 30.0, 0.0, 50.0), zoomScale = 2.0, screenScale = 2.0))
    }

    @Test
    fun computeSharpTileClampsToMaxTilePxWithExactScale() {
        val cover = Rect(0.0, 0.0, 1000.0, 1000.0)
        val visible = Rect(100.0, 100.0, 400.0, 200.0)
        // marginFraction = 0 -> clipRect is 400 x 200; requested scale = 10 * 2 = 20 -> 8000 x 4000 > 2048
        val spec = assertNotNull(
            computeSharpTile(cover, visible, zoomScale = 10.0, screenScale = 2.0, maxTilePx = 2048, marginFraction = 0.0),
        )
        assertEquals(Rect(100.0, 100.0, 400.0, 200.0), spec.clipRect)
        assertEquals(2048, spec.pixelWidth)
        assertEquals(1024, spec.pixelHeight)
        assertEquals(2048.0 / 400.0, spec.scale, 1e-9)
        assertTrue(abs(spec.clipRect.w * spec.scale - spec.pixelWidth) < 1e-6)
        assertTrue(abs(spec.clipRect.h * spec.scale - spec.pixelHeight) < 1e-6)

        // Extremely small zoom still keeps at least 1x1 pixel.
        val tiny = assertNotNull(computeSharpTile(cover, Rect(0.0, 0.0, 10.0, 10.0), zoomScale = 0.01, screenScale = 1.0, marginFraction = 0.0))
        assertEquals(1, tiny.pixelWidth)
        assertEquals(1, tiny.pixelHeight)
    }

    @Test
    fun rasterCacheHitsMissesFiltersAndLruEvictionRecycleOldSurfaces() {
        assertNotNull(Pdfium.open(testPdfBytes())).use { pdf ->
            PagedPdfRasterCache(maxBaseEntries = 2, maxRegionEntries = 2).use { cache ->
                // Base page cache hit does not increment baseRenderCount.
                val first = cache.baseSurface(pdf, pdfIndex = 0, turn = 0, wide = 40, high = 40)
                assertEquals(1, cache.baseRenderCount)
                val hit = cache.baseSurface(pdf, pdfIndex = 0, turn = 0, wide = 40, high = 40)
                assertSame(first, hit)
                assertEquals(1, cache.baseRenderCount)

                // Verify top-left is red, bottom-right is blue, top-right is white.
                val topLeft = first.pixel(10, 10)
                val bottomRight = first.pixel(30, 30)
                val topRight = first.pixel(30, 10)
                assertTrue(topLeft.r > 200 && topLeft.g < 40 && topLeft.b < 40, "expected red: $topLeft")
                assertTrue(bottomRight.b > 200 && bottomRight.r < 40 && bottomRight.g < 40, "expected blue: $bottomRight")
                assertEquals(Rgba(255, 255, 255), topRight)

                // Changing filter triggers a fresh render and applies DARK_INVERT.
                val darkPage0 = cache.baseSurface(pdf, pdfIndex = 0, turn = 0, wide = 40, high = 40, filter = IosPdfColorFilter.DARK_INVERT)
                assertEquals(2, cache.baseRenderCount)
                val invertedWhite = darkPage0.pixel(30, 10)
                assertTrue(invertedWhite.r < 30 && invertedWhite.g < 30 && invertedWhite.b < 30, "expected dark background: $invertedWhite")

                // Touch `first` so `darkPage0` becomes the LRU entry, then insert a 3rd entry (different size) to evict `darkPage0`.
                assertSame(first, cache.baseSurface(pdf, pdfIndex = 0, turn = 0, wide = 40, high = 40))
                assertEquals(2, cache.baseRenderCount)

                val resized = cache.baseSurface(pdf, pdfIndex = 0, turn = 0, wide = 60, high = 60)
                assertEquals(3, cache.baseRenderCount)
                assertEquals(60, resized.width)
                assertEquals(60, resized.height)

                // `darkPage0` was evicted and recycled, while `first` and `resized` stay valid.
                assertNull(darkPage0.snapshot(false))
                assertFailsWith<IllegalStateException> { darkPage0.pixel(0, 0) }
                assertEquals(Rgba(255, 255, 255), first.pixel(30, 10))
                assertEquals(Rgba(255, 255, 255), resized.pixel(45, 15))

                // Page 1 (solid black) with DARK_INVERT becomes light; evicts `first`.
                val darkPage1 = cache.baseSurface(pdf, pdfIndex = 1, turn = 0, wide = 40, high = 40, filter = IosPdfColorFilter.DARK_INVERT)
                assertEquals(4, cache.baseRenderCount)
                val invertedBlack = darkPage1.pixel(20, 20)
                assertTrue(invertedBlack.r > 220 && invertedBlack.g > 220 && invertedBlack.b > 220, "expected lightened black: $invertedBlack")
                assertNull(first.snapshot(false))
            }
        }
    }

    @Test
    fun regionSurfaceCachesTilesCropsAccuratelyAndDoesNotDoubleRotate() {
        assertNotNull(Pdfium.open(testPdfBytes())).use { pdf ->
            val cache = PagedPdfRasterCache(maxBaseEntries = 4, maxRegionEntries = 2)
            val redTile: CgSurface
            val blueTile: CgSurface
            val turnedTile: CgSurface
            try {
                // Full raster 200x200; top-left 100x100 covers the red quadrant.
                redTile = cache.regionSurface(pdf, pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100)
                assertEquals(1, cache.regionRenderCount)
                assertSame(
                    redTile,
                    cache.regionSurface(pdf, pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100),
                )
                assertEquals(1, cache.regionRenderCount)
                assertEquals(100, redTile.width)
                assertEquals(100, redTile.height)
                val redPx = redTile.pixel(50, 50)
                assertTrue(redPx.r > 200 && redPx.g < 40 && redPx.b < 40, "expected red tile: $redPx")

                // Bottom-right 100x100 covers the blue quadrant.
                blueTile = cache.regionSurface(pdf, pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 100, clipW = 100, clipH = 100)
                assertEquals(2, cache.regionRenderCount)
                val bluePx = blueTile.pixel(50, 50)
                assertTrue(bluePx.b > 200 && bluePx.r < 40 && bluePx.g < 40, "expected blue tile: $bluePx")

                // Turn = 1 (90° CW): top-left red rotates to top-right (clipX=100, clipY=0); width/height stay clipW x clipH (no double rotation).
                turnedTile = cache.regionSurface(pdf, pdfIndex = 0, turn = 1, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 0, clipW = 80, clipH = 60)
                assertEquals(3, cache.regionRenderCount)
                assertEquals(80, turnedTile.width)
                assertEquals(60, turnedTile.height)
                val turnedRed = turnedTile.pixel(40, 30)
                assertTrue(turnedRed.r > 200 && turnedRed.g < 40 && turnedRed.b < 40, "expected rotated red at top-right: $turnedRed")
                // LRU eviction recycled redTile.
                assertNull(redTile.snapshot(false))
            } finally {
                cache.close()
            }
            // close() recycled remaining cached tiles.
            assertNull(blueTile.snapshot(false))
            assertNull(turnedTile.snapshot(false))
        }
    }

    @Test
    fun hasBaseAndHasRegionProbeCacheWithoutSideEffectsOrLruMutation() {
        assertNotNull(Pdfium.open(testPdfBytes())).use { pdf ->
            PagedPdfRasterCache(maxBaseEntries = 2, maxRegionEntries = 2).use { cache ->
                // Base cache: miss before render, does not increment render count.
                assertFalse(cache.hasBase(pdfIndex = 0, turn = 0, wide = 40, high = 40))
                assertEquals(0, cache.baseRenderCount)

                cache.baseSurface(pdf, pdfIndex = 0, turn = 0, wide = 40, high = 40)
                assertEquals(1, cache.baseRenderCount)

                // Exact key hits; different filter, size, turn, or page misses; render count unchanged.
                assertTrue(cache.hasBase(pdfIndex = 0, turn = 0, wide = 40, high = 40))
                assertFalse(cache.hasBase(pdfIndex = 0, turn = 0, wide = 40, high = 40, filter = IosPdfColorFilter.DARK_INVERT))
                assertFalse(cache.hasBase(pdfIndex = 0, turn = 0, wide = 60, high = 40))
                assertFalse(cache.hasBase(pdfIndex = 0, turn = 1, wide = 40, high = 40))
                assertFalse(cache.hasBase(pdfIndex = 1, turn = 0, wide = 40, high = 40))
                assertEquals(1, cache.baseRenderCount)

                // Insert second base entry, probe first via hasBase (must NOT refresh LRU), insert third -> first evicted.
                cache.baseSurface(pdf, pdfIndex = 1, turn = 0, wide = 40, high = 40)
                assertTrue(cache.hasBase(pdfIndex = 0, turn = 0, wide = 40, high = 40))
                assertTrue(cache.hasBase(pdfIndex = 1, turn = 0, wide = 40, high = 40))
                assertEquals(2, cache.baseRenderCount)

                cache.baseSurface(pdf, pdfIndex = 0, turn = 0, wide = 80, high = 80)
                assertEquals(3, cache.baseRenderCount)
                assertFalse(cache.hasBase(pdfIndex = 0, turn = 0, wide = 40, high = 40))
                assertTrue(cache.hasBase(pdfIndex = 1, turn = 0, wide = 40, high = 40))
                assertTrue(cache.hasBase(pdfIndex = 0, turn = 0, wide = 80, high = 80))
                assertEquals(3, cache.baseRenderCount)

                // Region cache: miss before render, does not increment render count.
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100))
                assertEquals(0, cache.regionRenderCount)

                cache.regionSurface(pdf, pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100)
                assertEquals(1, cache.regionRenderCount)

                // Exact key hits; different filter, full size, clip, or turn misses; render count unchanged.
                assertTrue(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100))
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100, filter = IosPdfColorFilter.SEPIA_WARM))
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 300, fullHigh = 300, clipX = 0, clipY = 0, clipW = 100, clipH = 100))
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 50, clipY = 0, clipW = 100, clipH = 100))
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 80, clipH = 100))
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 1, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100))
                assertEquals(1, cache.regionRenderCount)

                // Insert second region entry, probe first via hasRegion (must NOT refresh LRU), insert third -> first evicted.
                cache.regionSurface(pdf, pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 100, clipW = 100, clipH = 100)
                assertTrue(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100))
                assertTrue(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 100, clipW = 100, clipH = 100))
                assertEquals(2, cache.regionRenderCount)

                cache.regionSurface(pdf, pdfIndex = 0, turn = 1, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 0, clipW = 80, clipH = 60)
                assertEquals(3, cache.regionRenderCount)
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 0, clipY = 0, clipW = 100, clipH = 100))
                assertTrue(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 100, clipW = 100, clipH = 100))
                assertTrue(cache.hasRegion(pdfIndex = 0, turn = 1, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 0, clipW = 80, clipH = 60))
                assertEquals(3, cache.regionRenderCount)

                // clear() clears both caches so all probes return false without changing render counts.
                cache.clear()
                assertFalse(cache.hasBase(pdfIndex = 1, turn = 0, wide = 40, high = 40))
                assertFalse(cache.hasBase(pdfIndex = 0, turn = 0, wide = 80, high = 80))
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 0, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 100, clipW = 100, clipH = 100))
                assertFalse(cache.hasRegion(pdfIndex = 0, turn = 1, fullWide = 200, fullHigh = 200, clipX = 100, clipY = 0, clipW = 80, clipH = 60))
                assertEquals(3, cache.baseRenderCount)
                assertEquals(3, cache.regionRenderCount)
            }
        }
    }
}

class PdfDisplayTilesTest {
    @Test fun fitAndSmallZoomUsePhysicalPixelsOnlyWhenNeeded() {
        val cover = Rect(-50.0, 10.0, 1000.0, 1400.0)
        assertTrue(pdfDisplayTiles(cover, cover, 1.5, 2100).isEmpty())
        val fit = pdfDisplayTiles(cover, cover, 2.0, 2560)
        assertEquals(6, fit.size)
        assertEquals(cover.left, fit.first().clipRect.left)
        assertEquals(cover.bottom, fit.last().clipRect.bottom)
        assertEquals(cover.right, fit.last().clipRect.right)
        assertTrue(fit.all { it.scale == 2.0 && it.pixelWidth <= 1025 && it.pixelHeight <= 1025 })
        assertTrue(pdfDisplayTiles(cover, cover, 1.6, 2100).isNotEmpty())
    }

    @Test fun zoomedPanReusesGridAndCoversSeams() {
        val page = Rect(0.0, 0.0, 2000.0, 3000.0)
        val tiles = pdfDisplayTiles(page, Rect(512.0, 0.0, 1024.0, 512.0), 4.0, 2560)
        assertEquals(8, tiles.size)
        assertTrue(tiles.all { it.scale == 4.0 && it.pixelWidth == 1025 && it.pixelHeight == 1025 })
        assertEquals(1.0, (tiles[0].clipRect.right - tiles[1].clipRect.left) * 4)
        assertEquals(1.0, (tiles[0].clipRect.bottom - tiles[4].clipRect.top) * 4)
        assertEquals(tiles[1], pdfDisplayTiles(page, Rect(770.0, 0.0, 10.0, 10.0), 4.0, 2560).single())
        assertTrue(pdfDisplayTiles(page, Rect(-500.0, 0.0, 100.0, 100.0), 4.0, 2560).isEmpty())
    }
}
