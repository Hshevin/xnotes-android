@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.pal.Renderer
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.*
import kotlin.test.*
import platform.Foundation.writeToFile
import platform.UIKit.UIImagePNGRepresentation

class CanvasRenderCacheTest {
    @Test fun scratchRendererReleasesItsContextEvenWhenDrawingIsInterrupted() {
        val surface = CgSurfaceFactory.create(8, 8)
        try {
            lateinit var retired: Renderer
            assertFailsWith<IllegalArgumentException> {
                surface.withRenderer {
                    retired = it
                    throw IllegalArgumentException("interrupted")
                }
            }
            assertFailsWith<IllegalStateException> { retired.translate(1.0, 1.0) }
            surface.withRenderer { it.fillRect(Rect(0.0, 0.0, 8.0, 8.0), Rgba(10, 10, 10)) }
            assertEquals(Rgba(10, 10, 10), surface.pixel(2, 2))
        } finally { surface.recycle() }
    }

    @Test fun zoomRefreshesOnlyThePictureAndLeavingTheViewReleasesIt() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val cache = CanvasRenderCache(ink)
        val file = KFiles.tempDirectory() / "canvas-${Uuids.random()}.png"
        val black = Rgba(0, 0, 0)
        val surface = CgSurfaceFactory.create(512, 256)
        try {
            surface.fill(black)
            assertTrue(UIImagePNGRepresentation(surface.image())!!.writeToFile(file.toString(), atomically = true))
            val image = ImageItem(ImageData(file, 512, 256), Rect(0.0, 0.0, 100.0, 50.0))
            val vector = ShapeItem(ShapeKind.LINE, Pt(0.0, 60.0), Pt(80.0, 60.0), black, 4.0)
            val visible = listOf(image, vector)
            fun frame(zoom: Double) = cache.prepare(visible, zoom, false, emptyMap())
            val first = frame(1.0)
            val mesh = first.getValue(vector)
            assertIs<MetalBakedMesh>(mesh.first())
            val picture = assertIs<MetalPicture>(first.getValue(image).single())
            assertEquals(128, picture.edge)
            assertSame(picture, frame(1.1).getValue(image).single())
            val zoomed = frame(4.0)
            val sharp = assertIs<MetalPicture>(zoomed.getValue(image).single())
            assertEquals(512, sharp.edge)
            assertSame(mesh, zoomed.getValue(vector))
            val pixels = ink.renderOffscreen(64, 64, Rgba(255, 255, 255), MetalViewport(0.0, 0.0, 1.0), listOf(sharp))
            assertEquals(0xFF000000.toInt(), pixels[25 * 64 + 25])
            assertEquals(0xFFFFFFFF.toInt(), pixels[60 * 64 + 25])
            assertSame(sharp, frame(1.0).getValue(image).single())
            assertFalse(image in cache.prepare(listOf(vector), 1.0, false, emptyMap()))
            assertNotSame(sharp, frame(1.0).getValue(image).single())

            val many = List(6) { ImageItem(image.image, Rect(it * 105.0, 0.0, 100.0, 50.0)) }
            fun render(items: List<CanvasItem>, zoom: Double) = cache.prepare(items, zoom, false, emptyMap())
            assertEquals(2, render(many, 1.0).size)
            assertTrue(cache.needsFrame)
            assertEquals(4, render(many, 1.0).size)
            assertEquals(6, render(many, 1.0).size)
            assertFalse(cache.needsFrame)
            val enlarging = render(many, 4.0)
            assertEquals(6, enlarging.size)
            assertEquals(2, enlarging.values.count { (it.single() as MetalPicture).edge == 512 })
            assertTrue(cache.needsFrame)
            val latest = render(many.takeLast(2), 4.0)
            assertEquals(many.takeLast(2).toSet(), latest.keys)
            assertFalse(cache.needsFrame)
        } finally {
            surface.recycle()
            KFiles.system.deleteRecursively(file)
        }
    }
}
