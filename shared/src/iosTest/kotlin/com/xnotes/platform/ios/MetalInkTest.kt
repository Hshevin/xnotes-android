package com.xnotes.platform.ios

import com.xnotes.core.infinite.MeshData
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Rgba
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MetalInkTest {

    private fun quad(l: Double, t: Double, r: Double, b: Double) = MeshData(
        doubleArrayOf(l, t, r, t, r, b, l, b),
        DoubleArray(8),
        intArrayOf(0, 1, 2, 0, 2, 3),
    )

    @Test
    fun aDeviceIsAvailable() {
        assertNotNull(MetalInk.createOrNull(), "Metal device missing on this simulator")
    }

    @Test
    fun movingLocalMeshAndPictureAcrossTheCanvasReusesTheBuffersAndMatchesThePixels() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val black = Rgba(0, 0, 0)
        val white = Rgba(255, 255, 255)
        val mesh = ink.bake(quad(0.0, 0.0, 8.0, 8.0), black)
        val surface = CgSurfaceFactory.create(8, 8)
        val picture = try {
            surface.fill(black)
            ink.picture(surface, Rect(12.0, 0.0, 8.0, 8.0))
        } finally { surface.recycle() }
        val buffers = ink.meshBufferAllocationCount
        val camera = MetalViewport(81000000.25, -76000000.5, 2.0)
        for (x in listOf(0, 10, 32)) {
            val at = Pt(camera.originX + x / 2.0, camera.originY)
            val pixels = ink.renderOffscreen(80, 16, white, camera, listOf(MetalPlaced(mesh, at), MetalPlaced(picture, at)))
            assertEquals(0xFF000000.toInt(), pixels[8 * 80 + x + 8])
            assertEquals(0xFFFFFFFF.toInt(), pixels[8 * 80 + x + 20])
            assertEquals(0xFF000000.toInt(), pixels[8 * 80 + x + 32])
            if (x > 0) assertEquals(0xFFFFFFFF.toInt(), pixels[8 * 80 + 3])
            assertEquals(buffers, ink.meshBufferAllocationCount)
        }
    }

    @Test
    fun meshesLandWhereTheViewportPutsThem() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val px = ink.renderOffscreen(
            width = 100, height = 50, background = Rgba(255, 255, 255),
            viewport = MetalViewport(originX = 0.0, originY = 0.0, scale = 0.5),
            meshes = listOf(MetalMesh(quad(100.0, 0.0, 200.0, 100.0), Rgba(0, 0, 0))),
        )
        assertEquals(100 * 50, px.size)
        assertEquals(0xFF000000.toInt(), px[25 * 100 + 75], "right half is ink")
        assertEquals(0xFFFFFFFF.toInt(), px[25 * 100 + 25], "left half is paper")
    }

    @Test
    fun laterMeshesDrawOnTopAndAlphaBlends() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val px = ink.renderOffscreen(
            width = 10, height = 10, background = Rgba(255, 255, 255),
            viewport = MetalViewport(0.0, 0.0, 1.0),
            meshes = listOf(
                MetalMesh(quad(0.0, 0.0, 10.0, 10.0), Rgba(0, 0, 0)),
                MetalMesh(quad(0.0, 0.0, 10.0, 10.0), Rgba(255, 255, 255, 128)),
            ),
        )
        val c = px[55]
        val g = (c shr 8) and 0xFF
        assertTrue(g in 124..132, "half-white over black should be mid grey, was ${g}")
    }

    @Test
    fun panningMovesContent() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val px = ink.renderOffscreen(
            width = 20, height = 20, background = Rgba(255, 255, 255),
            viewport = MetalViewport(originX = 100.0, originY = 100.0, scale = 1.0),
            meshes = listOf(MetalMesh(quad(100.0, 100.0, 110.0, 110.0), Rgba(0, 0, 0))),
        )
        assertEquals(0xFF000000.toInt(), px[5 * 20 + 5])
        assertEquals(0xFFFFFFFF.toInt(), px[15 * 20 + 15])
    }

    @Test
    fun msaaTextureIsReusedForSameSizeAndReallocatedOnResize() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val part = MetalMesh(quad(0.0, 0.0, 10.0, 10.0), Rgba(0, 0, 0))
        val viewport = MetalViewport(0.0, 0.0, 1.0)

        repeat(4) {
            ink.renderOffscreen(32, 24, Rgba(255, 255, 255), viewport, listOf(part))
            assertEquals(1, ink.msaaAllocationCount, "MSAA texture should be allocated once for 32x24")
        }

        ink.renderOffscreen(48, 24, Rgba(255, 255, 255), viewport, listOf(part))
        assertEquals(2, ink.msaaAllocationCount, "MSAA texture should reallocate when width changes")

        repeat(3) {
            ink.renderOffscreen(48, 24, Rgba(255, 255, 255), viewport, listOf(part))
            assertEquals(2, ink.msaaAllocationCount, "MSAA texture should stay reused at 48x24")
        }

        ink.renderOffscreen(48, 36, Rgba(255, 255, 255), viewport, listOf(part))
        assertEquals(3, ink.msaaAllocationCount, "MSAA texture should reallocate when height changes")
    }

    @Test
    fun bakedMeshMatchesUnbakedPixelForPixelAcrossViewportsWithoutReallocation() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val baseX = 1_000_000.0
        val baseY = -2_000_000.0
        val mesh = MeshData(
            positions = doubleArrayOf(
                baseX + 4.0, baseY + 6.0,
                baseX + 24.0, baseY + 6.0,
                baseX + 24.0, baseY + 18.0,
                baseX + 4.0, baseY + 18.0,
            ),
            offsets = doubleArrayOf(
                -0.2, -0.2,
                0.2, -0.2,
                0.2, 0.2,
                -0.2, 0.2,
            ),
            indices = intArrayOf(0, 1, 2, 0, 2, 3),
        )
        val color = Rgba(24, 96, 180, 220)
        val bg = Rgba(255, 255, 255)

        val baked = ink.bake(mesh, color)
        assertIs<MetalBakedMesh>(baked)
        assertEquals(2, ink.meshBufferAllocationCount, "bake should allocate vertex + index buffer once")

        val viewports = listOf(
            MetalViewport(originX = baseX, originY = baseY, scale = 1.0),
            MetalViewport(originX = baseX - 10.0, originY = baseY - 5.0, scale = 1.0),
            MetalViewport(originX = baseX + 2.0, originY = baseY + 3.0, scale = 2.0),
            MetalViewport(originX = baseX - 4.0, originY = baseY + 2.0, scale = 0.5),
            MetalViewport(originX = baseX + 10.5, originY = baseY - 7.25, scale = 1.5),
        )

        val bakedPixelsByViewport = viewports.map { vp ->
            ink.renderOffscreen(40, 32, bg, vp, listOf(baked))
        }
        assertEquals(2, ink.meshBufferAllocationCount, "rendering baked mesh must not allocate any GPU buffers")

        val unbaked = MetalMesh(mesh, color)
        for ((index, vp) in viewports.withIndex()) {
            val expected = ink.renderOffscreen(40, 32, bg, vp, listOf(unbaked))
            assertContentEquals(expected, bakedPixelsByViewport[index], "viewport #$index mismatch")
        }
        assertEquals(2 + viewports.size * 2, ink.meshBufferAllocationCount)
    }

    @Test
    fun bakedMeshSupportsNightInkAndEmptyMeshAllocatesNothing() {
        val ink = assertNotNull(MetalInk.createOrNull())
        val emptyBaked = ink.bake(MeshData.EMPTY, Rgba(0, 0, 0), nightInk = true)
        assertIs<MetalBakedMesh>(emptyBaked)
        assertEquals(0, ink.meshBufferAllocationCount, "baking an empty mesh must not allocate buffers")

        val emptyPixels = ink.renderOffscreen(
            width = 16, height = 16, background = Rgba(0, 0, 0),
            viewport = MetalViewport(0.0, 0.0, 1.0),
            meshes = listOf(emptyBaked),
        )
        assertEquals(0, ink.meshBufferAllocationCount)
        assertTrue(emptyPixels.all { it == Rgba(0, 0, 0).toArgb() })

        val blackQuad = quad(2.0, 2.0, 14.0, 14.0)
        val redQuad = quad(6.0, 6.0, 10.0, 10.0)
        val nightBlack = ink.bake(blackQuad, Rgba(0, 0, 0), nightInk = true)
        val nightRed = ink.bake(redQuad, Rgba(200, 20, 20), nightInk = true)
        val afterBake = ink.meshBufferAllocationCount
        assertEquals(4, afterBake)

        val pixels = ink.renderOffscreen(
            width = 16, height = 16, background = Rgba(0, 0, 0),
            viewport = MetalViewport(0.0, 0.0, 1.0),
            meshes = listOf(nightBlack, nightRed),
        )
        assertEquals(afterBake, ink.meshBufferAllocationCount)
        assertEquals(Rgba(0, 0, 0), Rgba.fromArgb(pixels[0]))
        assertEquals(Rgba(255, 255, 255), Rgba.fromArgb(pixels[3 * 16 + 3]), "black ink flips to white in nightInk")
        assertEquals(Rgba(200, 20, 20), Rgba.fromArgb(pixels[8 * 16 + 8]), "coloured ink stays coloured in nightInk")
    }
}
