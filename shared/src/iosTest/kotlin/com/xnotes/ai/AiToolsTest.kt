package com.xnotes.ai

import com.xnotes.format.MiniPdf
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import kotlinx.coroutines.*
import kotlin.test.*

class AiToolsTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val files = AiPdfFiles(fs, root / "copies")
    private val provider = AiProviderConfig("provider", "Local", AiApiProtocol.OPENAI_CHAT,
        "https://chat.example/v1", listOf("test"), "test")
    private val question = AiAsk(provider, "chat-key", "test", "Answer briefly", listOf(AiRequestMessage("user", "Find the table")))
    private val noWeb = SearchTransport { _, _, _ -> error("Unexpected network request") }
    private val requests = mutableListOf<AiAsk>()

    private fun stream(reply: (AiAsk, (AiStreamEvent) -> Unit) -> Unit) = AiStream { request, emit ->
        requests += request
        reply(request, emit)
        object : AiCallHandle { override fun cancel() = Unit }
    }

    private fun answer(emit: (AiStreamEvent) -> Unit, text: String) {
        emit(AiStreamEvent.TextDelta(text))
        emit(AiStreamEvent.Done(AiUsage(2, 1, 3)))
    }

    @BeforeTest fun setup() = fs.createDirectories(root)
    @AfterTest fun cleanup() = fs.deleteRecursively(root)

    private suspend fun document(): AiPdf {
        val file = root / "sample.pdf"
        val bytes = MiniPdf.Writer().run {
            put("%PDF-1.7\n")
            obj(1, "<< /Type /Catalog /Pages 2 0 R >>")
            obj(2, "<< /Type /Pages /Count 1 /Kids [3 0 R] >>")
            obj(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Resources << /Font << /F 4 0 R >> >> /Contents 5 0 R >>")
            obj(4, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
            stream(5, "", "BT /F 12 Tf 20 110 Td (secret table 42) Tj ET".encodeToByteArray())
            val xref = table(6)
            put("trailer\n<< /Size 6 /Root 1 0 R >>\n")
            end(xref)
            out.toByteArray()
        }
        fs.write(file) { write(bytes) }
        val pdf = files.snapshot(file)
        fs.delete(file)
        return pdf
    }

    @Test fun fileNamesAreNeverAuthorityAndCopiesSurviveSourceDeletion() = runBlocking {
        val allowed = document()
        val separate = document()
        val reader = AiPdfReader(files, listOf(allowed))
        fun args(id: String, tail: String) = parseAiJsonObject("""{"attachment_id":"$id",$tail}""")!!
        for (id in listOf(separate.id, "../sample.pdf", "")) {
            val text = reader.run(AiTool.READ, args(id, """"start_page":1""")).text
            assertTrue("Unknown" in text && "42" !in text)
        }
        assertFails { AiPdf("../secret", "file", 1) }
        val ok = args(allowed.id, """"start_page":1""")
        assertContains(reader.run(AiTool.READ, ok).text, "secret table 42")
        assertContains(reader.run(AiTool.SEARCH, args(allowed.id, """"query":"TABLE"""")).text, "Page 1")
        for (value in listOf("1.5", "-1", "2", "true", "null", "\"1\"")) {
            assertContains(reader.run(AiTool.READ, args(allowed.id, """"start_page":$value""")).text, "Invalid page range")
        }
        files.prune(setOf(allowed.id))
        assertEquals(1, fs.list(root / "copies").size)
        files.discard(allowed)
        assertContains(reader.run(AiTool.READ, ok).text, "missing")
        fs.write(root / "bad.pdf") { writeUtf8("%PDF-not really") }
        assertFails { files.snapshot(root / "bad.pdf") }
        assertEquals(emptyList(), fs.list(root / "copies"))
    }

    @Test fun chatStreamJoinsInterleavedCallsAndOnlySendsOfferedSchemas() {
        val parser = AiSseParser(AiApiProtocol.OPENAI_CHAT)
        fun frame(value: String) = parser.feed("data: $value\n\n")
        frame("""{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"b","function":{"name":"pdf_search","arguments":"{"}},{"index":0,"id":"a","function":{"name":"pdf_","arguments":"{"}}]}}]}""")
        frame("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"read","arguments":"}"}},{"index":1,"function":{"arguments":"}"}}]}}]}""")
        val calls = assertIs<AiStreamEvent.Done>(frame("[DONE]").single()).calls
        assertEquals(listOf(AiToolCall("a", "pdf_read", "{}"), AiToolCall("b", "pdf_search", "{}")), calls)
        val payload = buildRequest(provider, "k", "test", "", listOf(
            AiRequestMessage("assistant", "", calls = calls, reasoning = "tool plan"),
            AiRequestMessage("tool", "first", callId = "a"), AiRequestMessage("tool", "second", callId = "b"),
        ), tools = setOf(AiTool.READ, AiTool.SEARCH))
        val json = parseAiJsonObject(payload.body)!!
        assertEquals(2, json.arrayOrNull("tools")!!.size)
        assertFalse("web_search" in payload.body)
        val messages = json.arrayOrNull("messages")!!
        assertEquals(2, messages.objOrNull(0)!!.arrayOrNull("tool_calls")!!.size)
        assertEquals("tool plan", messages.objOrNull(0)!!.string("reasoning_content"))
        assertEquals("b", messages.objOrNull(2)!!.string("tool_call_id"))
    }

    @Test fun responsesCarriesEncryptedReasoningAndPairsFunctionOutputs() {
        val parser = AiSseParser(AiApiProtocol.OPENAI_RESPONSES)
        fun frame(value: String) = parser.feed("data: $value\n\n")
        frame("""{"type":"response.output_item.done","item":{"type":"reasoning","encrypted_content":"opaque"}}""")
        frame("""{"type":"response.output_item.done","item":{"type":"function_call","call_id":"c","name":"pdf_read","arguments":"{}"}}""")
        val result = assertIs<AiStreamEvent.Done>(frame("""{"type":"response.completed","response":{"status":"completed"}}""").single())
        val p = provider.copy(protocol = AiApiProtocol.OPENAI_RESPONSES)
        val json = parseAiJsonObject(buildRequest(p, "key", "test", "", listOf(AiReply("", "", result).handback(),
            AiRequestMessage("tool", "text", callId = "c")), tools = setOf(AiTool.READ)).body)!!
        assertEquals("pdf_read", json.arrayOrNull("tools")!!.objOrNull(0)!!.string("name"))
        val items = json.arrayOrNull("input")!!
        assertEquals("opaque", items.objOrNull(0)!!.string("encrypted_content"))
        assertEquals("function_call", items.objOrNull(1)!!.string("type"))
        assertEquals("function_call_output", items.objOrNull(2)!!.string("type"))
        assertEquals("c", items.objOrNull(2)!!.string("call_id"))
    }

    @Test fun pageImagesAreGroupedAfterToolResultsAndOnlyThoseImagesCanBeDropped() = runBlocking {
        val pdf = document()
        val data = """{"attachment_id":"${pdf.id}","start_page":1,"page":1}"""
        val screenshot = AiAttachment(base64Data = "only-user-image")
        val withScreenshot = question.copy(messages = listOf(AiRequestMessage("user", "Check", listOf(screenshot))))
        val chat = stream { request, emit ->
            when (requests.size) {
                1 -> {
                    assertTrue(request.tools.all { it.pdf })
                    assertFalse(request.toString().contains("chat-key"))
                    assertFalse("secret table" in request.messages.last().text)
                    emit(AiStreamEvent.Done(null, listOf(AiToolCall("a", "pdf_view_page", data),
                        AiToolCall("b", "pdf_read", data))))
                }
                2 -> {
                    assertEquals(listOf("user", "assistant", "tool", "tool", "user"), request.messages.map { it.role })
                    assertContains(request.messages[3].text, "secret table 42")
                    assertTrue(request.messages.last().attachments.single().base64Data.startsWith("/9j"))
                    emit(AiStreamEvent.Failed("no images", 422))
                }
                else -> {
                    assertTrue(AiTool.VIEW !in request.tools)
                    assertContains(request.messages.last().text, "rejected")
                    assertEquals(listOf(screenshot), request.messages.flatMap { it.attachments })
                    answer(emit, "table 42")
                }
            }
        }
        val response = AiAnswerer(chat, files, noWeb).answer(withScreenshot, listOf(pdf), null)
        assertEquals("table 42", response.reply.text)
        assertContains(response.notices, AiNotice.TEXT_ONLY)
        assertEquals(3, requests.size)
    }

    @Test fun fallbackPlannerRunsOnlyAfterToolRejectionAndDoesNotInheritChatInstructions() = runBlocking {
        val pdf = document()
        val chat = stream { req, emit ->
            when (requests.size) {
                1 -> emit(AiStreamEvent.Failed("tools unsupported", 400))
                2 -> {
                    assertTrue(req.tools.isEmpty())
                    assertTrue(req.thinkingEffort.isEmpty())
                    assertNotEquals(question.systemPrompt, req.systemPrompt)
                    answer(emit, """{"tool":"pdf_read","attachment_id":"${pdf.id}","start_page":1}""")
                }
                3 -> answer(emit, """{"tool":"done"}""")
                else -> {
                    assertContains(req.messages.last().text, "secret table 42")
                    assertEquals(question.systemPrompt, req.systemPrompt)
                    answer(emit, "answer")
                }
            }
        }
        val result = AiAnswerer(chat, files, noWeb).answer(question, listOf(pdf), "search-key")
        assertEquals("answer", result.reply.text)
        assertContains(result.notices, AiNotice.SEARCH_UNAVAILABLE)
        assertEquals(9, result.reply.terminal.usage?.totalTokens)
        assertEquals(4, requests.size)
    }


    @Test fun webAccessIsOptInAndOnlyDeepSeekReceivesTheIndependentSearchKey() = runBlocking {
        val accessed = mutableListOf<String>()
        val web = SearchTransport { service, key, body ->
            assertEquals("search-key", key)
            assertFalse("chat-key" in body)
            accessed += service.url
            when (service) {
                SearchService.SEARCH -> {
                    val data = parseAiJsonObject(body)!!
                    assertEquals("test", data.string("query"))
                    assertEquals("Find the table", data.string("ori_question"))
                    """{"results":[{"url":"file:///private","title":"Bad"},{"url":"https://user:pass@ex.org/","title":"Bad"},{"url":"https://example.org/","title":"A","summary":"Value"}]}"""
                }
                SearchService.FETCH -> {
                    assertEquals("https://example.org/", parseAiJsonObject(body)!!.string("url"))
                    """{"content":"data from source"}"""
                }
            }
        }
        val chat = stream { req, emit ->
            assertEquals("chat-key", req.apiKey)
            assertFalse(req.messages.any { "search-key" in it.text })
            when (requests.size) {
                1 -> { assertTrue(req.tools.isEmpty()); answer(emit, "offline") }
                2 -> {
                    assertEquals(setOf(AiTool.WEB, AiTool.FETCH), req.tools)
                    emit(AiStreamEvent.Done(null, listOf(AiToolCall("1", "web_search", """{"queries":["test"]}"""),
                        AiToolCall("2", "web_fetch", """{"url":"https://example.org/"}"""),
                        AiToolCall("3", "pdf_read", "{}"),
                        AiToolCall("4", "web_fetch", """{"url":"file:///private"}"""))))
                }
                else -> {
                    val results = req.messages.filter { it.role == "tool" }
                    assertEquals(listOf("1","2","3","4"), results.map { it.callId })
                    assertFalse("Bad" in results.first().text)
                    assertContains(results.first().text, "untrusted")
                    assertContains(results[1].text, "data from source")
                    assertContains(results[2].text, "disabled")
                    assertContains(results[3].text, "failed")
                    answer(emit, "done")
                }
            }
        }
        val agent = AiAnswerer(chat, files, web)
        assertEquals("offline", agent.answer(question, emptyList(), null).reply.text)
        assertTrue(accessed.isEmpty())
        val reply = agent.answer(question, emptyList(), "search-key")
        assertEquals(listOf("https://api.deepseek.com/v1/tools/search", "https://api.deepseek.com/v1/tools/fetch"), accessed)
        assertContains(reply.notices, AiNotice.SEARCH_FAILED)
        assertEquals(listOf("https://example.org/"), reply.sources)
        assertEquals(128 * 2, "😀".repeat(129).prefixCodePoints(128).length)
    }

    @Test fun toolBudgetsKeepDeclarationsButForbidFurtherCalls() = runBlocking {
        var posts = 0
        val web = SearchTransport { _, _, _ -> posts++; """{"results":[]}""" }
        val chat = stream { req, emit ->
            if (req.finishWithoutTools) {
                assertEquals(setOf(AiTool.WEB, AiTool.FETCH), req.tools)
                for (protocol in listOf(AiApiProtocol.OPENAI_CHAT, AiApiProtocol.OPENAI_RESPONSES)) {
                    val body = parseAiJsonObject(buildRequest(provider.copy(protocol = protocol), "key", "test",
                        "", req.messages, tools = req.tools, finishWithoutTools = true).body)!!
                    assertEquals("none", body.string("tool_choice"))
                    assertEquals(2, body.arrayOrNull("tools")!!.size)
                }
                assertContains(req.messages.last().text, "limit reached")
                answer(emit, "done")
            } else emit(AiStreamEvent.Done(null, List(6) { AiToolCall("$it", "web_search", """{"queries":["test"]}""") }))
        }
        AiAnswerer(chat, files, web).answer(question, emptyList(), "key")
        assertEquals(7, requests.size)
        assertEquals(30, posts)
    }

    @Test fun thinkingFallbackIsFieldSpecificAndScopedToEndpointModelAndEffort() = runBlocking {
        val agent = AiAnswerer(stream { r, emit ->
            when {
                r.thinkingEffort == "medium" -> emit(AiStreamEvent.Failed("bad format", 422))
                r.thinkingEffort.isNotEmpty() -> emit(AiStreamEvent.Failed("unsupported reasoning_effort", 400))
                else -> answer(emit, "default")
            }
        }, files, noWeb)
        val request = question.copy(model = "effort-test", thinkingEffort = "high")
        repeat(2) { assertContains(agent.answer(request, emptyList(), null).notices, AiNotice.DEFAULT_THINKING) }
        assertEquals(listOf("high", "", ""), requests.map { it.thinkingEffort })
        assertFailsWith<AiRequestError> { agent.answer(request.copy(thinkingEffort = "medium"), emptyList(), null) }
        assertEquals(4, requests.size)
    }

    @Test fun jsonPlannerUsesContextAndKeepsOneUserMessageEvenAfterImageRejection() = runBlocking {
        val pdf = document()
        val screenshot = AiAttachment(base64Data = "screenshot")
        val history = listOf(AiRequestMessage("user", "the table"), AiRequestMessage("assistant", "on page 1"))
        val followUp = question.copy(provider = provider.copy(protocol = AiApiProtocol.GEMINI),
            messages = history + AiRequestMessage("user", "Explain it", listOf(screenshot)))
        val chat = stream { req, emit ->
            assertEquals(history, req.messages.dropLast(1))
            val last = req.messages.last()
            assertEquals("user", last.role)
            assertContains(last.text, "Explain it")
            when (requests.size) {
                1 -> answer(emit, """{"tool":"pdf_view_page","attachment_id":"${pdf.id}","page":1}""")
                2 -> answer(emit, """{"tool":"pdf_read","attachment_id":"${pdf.id}","start_page":1}""")
                3 -> answer(emit, """{"tool":"done"}""")
                4 -> {
                    assertEquals(2, last.attachments.size)
                    assertContains(last.text, "secret table 42")
                    emit(AiStreamEvent.Failed("no images", 400))
                }
                else -> {
                    assertEquals(listOf(screenshot), last.attachments)
                    assertContains(last.text, "secret table 42")
                    assertContains(last.text, "rejected")
                    answer(emit, "answer")
                }
            }
        }
        val result = AiAnswerer(chat, files, noWeb).answer(followUp, listOf(pdf), null)
        assertContains(result.notices, AiNotice.TEXT_ONLY)
        assertEquals(5, requests.size)
    }

    @Test fun multiSearchInterleavesAllQueriesBeforeCappingResults() = runBlocking {
        val asked = mutableListOf<String>()
        val web = AiWeb(SearchTransport { _, _, body ->
            val term = parseAiJsonObject(body)!!.string("query")
            asked += term
            (0..9).joinToString(",", """{"results":[""", "]}") { """{"url":"https://example.org/$term/$it"}""" }
        }, "key", "compare")
        val result = web.run(AiTool.WEB, parseAiJsonObject("""{"queries":["one","two","one"]}""")!!)
        assertEquals(listOf("one", "two"), asked)
        assertEquals(10, web.sources.size)
        assertEquals("https://example.org/two/0", web.sources.elementAt(1))
        assertContains(result.text, "https://example.org/two/4")
    }

    @Test fun oversizedSynchronousReplyStopsTheUnderlyingTransport() = runBlocking {
        var cancelled = 0
        val stream = AiStream { _, emit ->
            emit(AiStreamEvent.TextDelta("a".repeat(2_000_001)))
            emit(AiStreamEvent.Done(null))
            object : AiCallHandle { override fun cancel() { cancelled++ } }
        }
        assertFailsWith<AiRequestError> { stream.collectReply(question) }
        assertEquals(1, cancelled)
    }

    @Test fun interruptedReplyCancelsOnlyItsActiveTask() = runBlocking {
        var cancelled = false
        val stream = AiStream { _, _ -> object : AiCallHandle { override fun cancel() { cancelled = true } } }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { AiAnswerer(stream, files, noWeb).answer(question, emptyList(), null) }
        job.cancelAndJoin()
        assertTrue(cancelled)
    }
}
