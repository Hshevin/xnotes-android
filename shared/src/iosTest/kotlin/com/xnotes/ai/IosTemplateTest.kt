package com.xnotes.ai

import com.xnotes.core.model.PageStyle
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.template.TemplateKind
import com.xnotes.format.TemplatePackage
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import okio.Buffer
import okio.use
import platform.Foundation.NSError
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorTimedOut
import platform.Foundation.base64EncodedStringWithOptions
import platform.UIKit.UIImageJPEGRepresentation
import kotlin.test.*

class IosTemplateTest {
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = root / "Documents"
    private val fs = KFiles.system
    private val library = IosTemplateLibrary(docs)
    private val writer = AiTemplateRoute(AiProviderConfig("text", "Writer", AiApiProtocol.OPENAI_CHAT,
        "https://writer.example/v1", listOf("text"), "text"), "text", "text-key")
    private val painter = AiTemplateRoute(AiProviderConfig("paint", "Painter", AiApiProtocol.OPENAI_RESPONSES,
        "https://paint.example/v1/responses", emptyList(), "", imageModels = listOf("dall-e-3")), "dall-e-3", "paint-key")
    private val page = """{"xtemplate":1,"name":"Dots","items":[{"type":"dot","cx":"1","cy":"2"}]}"""
    private val cover = """{"xtemplate":1,"kind":"cover","name":"images/cover.png","items":[{"type":"image","src":"images\/cover.png","fit":"cover"}]}"""
    private val prompt = "```json\n$cover\n```\n```prompt\nPortrait plum tree.\n```"
    private val asks = mutableListOf<AiAsk>()
    private val stages = mutableListOf<AiTemplateSpec.Stage>()
    private val replies = mutableListOf<String>()
    private var paints = 0
    private var imageError: AiRequestError? = null
    private var expectedImageKey = "paint-key"
    private val engine = IosAiTemplates(AiStream { ask, emit ->
        asks += ask
        emit(AiStreamEvent.TextDelta(replies.removeAt(0)))
        emit(AiStreamEvent.Done(null))
        object : AiCallHandle { override fun cancel() = Unit }
    }) { url, key, body, post ->
        paints++
        assertEquals("https://paint.example/v1/images/generations", url)
        assertEquals(expectedImageKey, key)
        assertEquals(240.0, post.timeoutSeconds)
        assertEquals(AiImageSpec.MAX_RESPONSE, post.limit)
        val sent = parseAiJsonObject(body)!!
        assertEquals("dall-e-3", sent.string("model"))
        assertEquals("Portrait plum tree.", sent.string("prompt"))
        assertEquals("b64_json", sent.string("response_format"))
        assertEquals("1024x1792", sent.string("size"))
        assertEquals(1, sent.intOrNull("n"))
        imageError?.let { throw it }
        val surface = CgSurfaceFactory.opaqueArgb(IntArray(64) { 0xFFBBBBBB.toInt() }, 8, 8)
        try {
            val encoded = checkNotNull(UIImageJPEGRepresentation(surface.image(), 0.95)).base64EncodedStringWithOptions(0u)
            """{"data":[{"b64_json":"$encoded"}]}"""
        } finally { surface.recycle() }
    }

    @BeforeTest fun setUp() = fs.createDirectories(docs)
    @AfterTest fun tearDown() = fs.deleteRecursively(root)

    private suspend fun make(kind: TemplateKind) =
        engine.generate(" plum tree ", kind, writer, painter, "") { stages += it }

    @Test fun imageFailuresKeepTheirStatusWithoutExposingKeysOrErrorPages() {
        assertEquals(120.0, JsonPost.SEARCH.timeoutSeconds)
        assertEquals(4 * 1024 * 1024, JsonPost.SEARCH.limit)
        for (status in listOf(400, 401, 403, 429, 503)) {
            val reply = Buffer().writeUtf8("""{"error":{"message":"Rejected\npaint-key"}}""")
            val error = assertFailsWith<AiRequestError> { readJsonReply(status, reply, null, listOf(painter.key)) }
            assertEquals(status, error.status)
            assertEquals("HTTP $status: Rejected ***", error.message)
        }
        val refusal = Buffer().writeUtf8("""{"error":{"message":"Content policy (key-A)"}}""")
        assertEquals("HTTP 403: Content policy (***)", assertFailsWith<AiRequestError> {
            readJsonReply(403, refusal, null, listOf("key-A"))
        }.message)
        val html = Buffer().writeUtf8("<html>paint-key</html>")
        assertEquals("HTTP 502", assertFailsWith<AiRequestError> {
            readJsonReply(502, html, null, listOf(painter.key))
        }.message)
        val timeout = NSError.errorWithDomain(NSURLErrorDomain, NSURLErrorTimedOut.toLong(), null)
        val interrupted = assertFailsWith<AiRequestError> { readJsonReply(200, Buffer(), timeout, emptyList()) }
        assertEquals(AiRequestError.Reason.TIMEOUT, interrupted.reason)
        assertNull(interrupted.status)
        assertEquals("{}", readJsonReply(200, Buffer().writeUtf8("{}"), null, emptyList()))
    }

    @Test fun failedPaintingCanRetryWithTheNewImageKeyWithoutRewriting() = runBlocking {
        replies += prompt
        imageError = AiRequestError(401, "Rejected")
        var draft: AiTemplateSpec.CheckedCover? = null
        val error = assertFailsWith<AiRequestError> {
            engine.generate("plum tree", TemplateKind.COVER, writer, painter, "",
                onCoverChecked = { draft = it }) { stages += it }
        }
        assertEquals(401, error.status)
        assertEquals(1, paints)
        assertTrue(TemplateCatalog.imported(docs).isEmpty())
        val checked = assertNotNull(draft)
        assertFailsWith<IllegalArgumentException> { engine.retryCover(checked, writer) }
        assertEquals(1, paints)
        imageError = null
        expectedImageKey = "new-image-key"
        val result = engine.retryCover(checked, AiTemplateRoute(painter.provider, painter.model, expectedImageKey))
        assertEquals(1, asks.size)
        assertEquals(2, paints)
        assertContains(result.json, """"name":"images/cover.png"""")
        assertContains(result.json, """"src":"images/cover.jpg"""")
        assertEquals(TemplateKind.COVER, library.install(result).template.kind)
    }

    @Test fun invalidIllustratedCoversNeverBecomeRetryable() = runBlocking {
        repeat(AiTemplateSpec.MAX_ATTEMPTS) { replies += cover }
        assertFailsWith<AiTemplateSpec.Invalid> {
            engine.generate("plum tree", TemplateKind.COVER, writer, painter, "",
                onCoverChecked = { fail("A cover without a picture description cannot be retried") }) {}
        }
        assertEquals(0, paints)
    }

    @Test fun correctedTemplatePaintsOnceThenEmbedsBothTemplatesInANewNote() = runBlocking {
        replies += listOf(page, cover, prompt, page)
        val generated = make(TemplateKind.COVER)
        assertEquals(3, asks.size)
        assertTrue(asks.all { it.apiKey == "text-key" && it.tools.isEmpty() && it.maxTokens >= 16000 })
        assertContains(asks.first().systemPrompt, "xtemplate for AI assistants")
        assertContains(asks.first().systemPrompt, "In-app generation")
        assertEquals("plum tree", asks.first().messages.single().text)
        assertContains(asks.last().messages.last().text, "No picture description")
        assertEquals(AiTemplateSpec.Stage.Painting, stages.last())
        assertEquals("images/cover.jpg", generated.src)
        assertContains(generated.json, """"name":"images/cover.png"""")
        assertContains(generated.json, """"src":"images/cover.jpg"""")
        val front = library.install(generated)
        val body = library.install(make(TemplateKind.PAGE))
        assertEquals(1, paints)
        assertEquals(TemplateKind.COVER, front.template.kind)
        assertEquals(TemplateKind.PAGE, body.template.kind)
        assertEquals(2, TemplateCatalog.imported(docs).size)
        val store = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
        val setup = LiteNoteSetup(210.0, 297.0, PageStyle(template = body.key), PageStyle(template = front.key))
        val path = assertIs<LiteOpen.Opened>(store.create(docs, "Plum", setup)).session.use { it.path }
        fs.deleteRecursively(docs / ".xnote" / "templates")
        assertIs<LiteOpen.Opened>(store.open(path)).session.use {
            val note = assertNotNull(it.note)
            assertEquals(2, note.pages.size)
            assertTrue(note.pages.first().cover)
            assertEquals(page, note.templates[body.key])
            val pkg = assertNotNull(note.templatePackages[front.key])
            assertEquals(generated.json, TemplatePackage.readJson(pkg))
            assertTrue(TemplatePackage.extract(pkg, generated.src, root / "export.jpg"))
            assertEquals(8, CgImageCodec.probeFile((root / "export.jpg").toString())?.width)
        }
    }

    @Test fun modelCannotDropNodesLeaveEmptyGroupsOrLaunchImageOnInvalidTemplate() = runBlocking {
        replies += listOf(
            """{"xtemplate":1,"items":[{"type":"rect"},null]}""",
            """{"xtemplate":1,"items":[{"type":"group","children":[]}]}""",
            """{"xtemplate":1,"items":[{"type":"rect"},{"type":"missing"}]}""")
        val error = assertFailsWith<AiTemplateSpec.Invalid> { make(TemplateKind.PAGE) }
        assertContains(error.reason, "1 of its 2")
        assertEquals(AiTemplateSpec.MAX_ATTEMPTS, asks.size)
        assertEquals(0, paints)
        assertTrue(TemplateCatalog.imported(docs).isEmpty())
    }

    @Test fun invalidImageRepliesCannotPublishAFaultyCover() = runBlocking {
        for (raw in listOf("""{"data":[{"url":"https://example.org/picture"}]}""",
            """{"data":[{"b64_json":123}]}""", """{"data":[{"b64_json":"not-a-picture"}]}""")) {
            assertFailsWith<InvalidCoverImage> { engine.decodePicture(raw) }
        }
        val bogus = AiImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), "jpg")
        assertFailsWith<InvalidCoverImage> { library.install(AiTemplateSpec.Generated(cover, bogus)) }
        val payload = "/9j/" + "AAAA".repeat(265_000)
        assertTrue(engine.decodePicture("""{"data":[{"b64_json":"$payload"}]}""").bytes.size > 780_000)
        assertTrue(TemplateCatalog.imported(docs).isEmpty())
    }

    @Test fun cancellationAfterCheckingNeverCallsPainterOrPublishes() = runBlocking {
        replies.add(prompt)
        val job = launch {
            val made = engine.generate("cover", TemplateKind.COVER, writer, painter, "") {
                if (it is AiTemplateSpec.Stage.Checking) cancel()
            }
            library.install(made)
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(0, paints)
        assertTrue(TemplateCatalog.imported(docs).isEmpty())
    }
}
