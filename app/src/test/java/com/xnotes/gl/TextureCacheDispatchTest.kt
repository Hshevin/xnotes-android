package com.xnotes.gl

import android.graphics.Bitmap
import com.xnotes.core.model.ImageData
import com.xnotes.platform.ImageDecoder
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBitmapFactory
import java.io.File
import java.util.concurrent.RejectedExecutionException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class TextureCacheDispatchTest {
    @Test fun rapidPanningDoesNotAccumulateStaleWorkOnABlockedExecutor() {
        val images = List(200) { ImageData(File("queued-$it"), 512, 512) }
        val decoded = mutableListOf<ImageData>()
        val cache = TextureCache { image, _ -> decoded += image; null }
        val queue = ArrayDeque<Runnable>()
        try {
            cache.retainSources(Any(), images)
            fun frame(pair: List<ImageData>) {
                val targets = pair.associateWithTo(mutableMapOf()) { 128 }
                cache.beginFrame(targets)
                for ((image, edge) in targets) cache.textureFor(image, edge) { queue.addLast(it) }
            }
            images.chunked(2).forEach(::frame)
            assertEquals(2, queue.size)
            while (queue.isNotEmpty()) queue.removeFirst().run()
            assertTrue(decoded.isEmpty())
            frame(images.takeLast(2))
            while (queue.isNotEmpty()) queue.removeFirst().run()
            assertEquals(images.takeLast(2), decoded)
        } finally { cache.release() }
    }

    @Test
    @Config(shadows = [CanvasHaloInvalidationTest.Gles::class])
    fun aNewVisiblePictureEvictsTheOffscreenTextureAndKeepsTheVisibleOne() {
        val images = List(3) { ImageData(File("page-$it"), 128, 128) }
        val budget = 2L * 128 * 128 * 4
        val cache = TextureCache(budget) { _, edge -> Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888) }
        try {
            cache.onContextCreated(1)
            cache.retainSources(Any(), images)
            fun draw(vararg indices: Int) {
                val wanted = indices.map { images[it] }.associateWithTo(mutableMapOf()) { 128 }
                cache.beginFrame(wanted)
                for ((image, target) in wanted) cache.textureFor(image, target, Runnable::run)
                cache.beginFrame(wanted)
                assertTrue(cache.residentBytes <= budget)
            }
            draw(0, 1)
            draw(1)
            draw(0, 2)
            for (i in listOf(0, 2)) {
                assertTrue(cache.textureFor(images[i], 128) { fail("Visible image must not be evicted") } != 0)
            }
            assertEquals(0, cache.textureFor(images[1], 128, Runnable::run))
        } finally { cache.release() }
    }

    @Test
    @Config(shadows = [CanvasHaloInvalidationTest.Gles::class])
    fun twoHundredImagesSettleWithinTheBudgetWithoutRequeueingVisiblePictures() {
        val budget = 4L * 1024 * 1024
        val images = List(200) { ImageData(File("source-$it"), 2048, 2048) }
        val calls = mutableListOf<Int>()
        val cache = TextureCache(budget) { _, edge ->
            calls += edge
            Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
        }
        val queue = ArrayDeque<Runnable>()
        try {
            cache.onContextCreated(1)
            cache.retainSources(Any(), images)
            repeat(105) {
                val wanted = images.associateWithTo(mutableMapOf()) { cache.desiredEdge(it, 1200.0) }
                cache.beginFrame(wanted)
                for ((image, edge) in wanted) cache.textureFor(image, edge) { queue.addLast(it) }
                assertTrue(cache.pendingCount <= 2 && queue.size <= 2)
                assertTrue(cache.residentBytes <= budget)
                while (queue.isNotEmpty()) queue.removeFirst().run()
            }
            assertEquals(200, calls.size)
            assertEquals(setOf(64), calls.toSet())
            assertEquals(200, cache.textureCount)
            assertEquals(0, cache.pendingCount)
        } finally { cache.release() }
    }

    @Before fun rejectInvalidImageBytes() {
        ShadowBitmapFactory.setAllowInvalidImageData(false)
    }

    @After fun restoreBitmapFactoryDefault() {
        ShadowBitmapFactory.setAllowInvalidImageData(true)
    }

    @Test fun nullDecodeSettlesPendingAndRetriesAreBoundedUntilAnExplicitRecovery() = withFixture { f ->
        repeat(2) { attempt ->
            f.request()
            assertEquals(attempt + 1, f.submissions)
            assertEquals(1, f.cache.pendingCount)
            repeat(4) { f.request() }
            assertEquals("same pending target is not submitted twice", attempt + 1, f.submissions)
            assertEquals(1, f.work.size)

            f.work.removeFirst().run()
            f.cache.uploadPending()

            assertEquals("null decode must complete its pending request", 0, f.cache.pendingCount)
            assertEquals(0, f.cache.textureCount)
            assertEquals(0L, f.cache.residentBytes)
        }

        repeat(8) {
            f.cache.beginFrame(mutableMapOf(f.image to 128))
            f.request()
            f.cache.uploadPending()
        }
        assertEquals("bad input must not be decoded on every frame", 2, f.submissions)
        assertTrue(f.work.isEmpty())
        assertEquals(0, f.cache.pendingCount)

        f.cache.onContextCreated(2)
        f.request()
        assertEquals(3, f.submissions)
        assertEquals(1, f.work.size)
        f.work.removeFirst().run()
        f.cache.uploadPending()
        assertEquals(0, f.cache.pendingCount)
        assertEquals(0, f.cache.textureCount)
        assertTrue("decode failure must not delete its borrowed source", f.file.isFile)
    }

    @Test fun executorRejectionDoesNotEscapeAndTheNextUploadSettlesIt() = withFixture { f ->
        var rejectedSubmissions = 0
        val escaped = runCatching {
            assertEquals(0, f.cache.textureFor(f.image, 128) {
                rejectedSubmissions++
                throw RejectedExecutionException("fixture executor rejected work")
            })
        }.exceptionOrNull()

        assertNull("ordinary executor rejection is a failed request, not a renderer exception", escaped)
        assertEquals(1, rejectedSubmissions)
        f.cache.uploadPending()
        assertEquals(0, f.cache.pendingCount)
        assertEquals(0, f.cache.textureCount)
        assertEquals(0L, f.cache.residentBytes)

        f.request()
        repeat(4) { f.request() }
        assertEquals("settled rejection permits one bounded retry", 1, f.submissions)
        assertEquals(1, f.work.size)
        f.work.removeFirst().run()
        f.cache.uploadPending()
        assertEquals(0, f.cache.pendingCount)
        assertTrue(f.file.isFile)
    }

    private class Fixture {
        val file = File.createTempFile("texture-dispatch-", ".invalid", RuntimeEnvironment.getApplication().cacheDir)
        val image = ImageData(file, 512, 512)
        val cache = TextureCache()
        val work = ArrayDeque<Runnable>()
        var submissions = 0
            private set

        init {
            file.writeText("This is deliberately not an encoded image.")
            cache.onContextCreated(1)
            cache.retainSources(Any(), listOf(image))
        }

        fun assertInvalidSource() {
            val result = ImageDecoder.decodeSampledFile(file.path, 128, 128)
            try {
                assertNull("fixture must exercise the actual decoder's null path", result)
            } finally { result?.recycle() }
        }

        fun request() {
            assertEquals(0, cache.textureFor(image, 128) {
                submissions++
                work.addLast(it)
            })
        }

        fun close() {
            work.clear()
            try { cache.release() } finally { file.delete() }
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val fixture = Fixture()
        try {
            fixture.assertInvalidSource()
            test(fixture)
        } finally { fixture.close() }
    }
}
