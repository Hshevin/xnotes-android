package com.xnotes.ai

import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import okio.Path
import kotlin.test.*

private class MemoryKeyStore : AiKeyStore {
    val map = mutableMapOf<String, String>()
    override fun get(providerId: String): String? = map[providerId]
    override fun set(providerId: String, apiKey: String) { map[providerId] = apiKey }
    override fun delete(providerId: String) { map.remove(providerId) }
}

class IosAiTest {
    private fun tempDir(): Path {
        val dir = KFiles.tempDirectory() / ("ai-test-" + Uuids.random())
        KFiles.system.createDirectories(dir)
        return dir
    }

    private fun withTempDir(block: (Path) -> Unit) {
        val dir = tempDir()
        try {
            block(dir)
        } finally {
            KFiles.system.deleteRecursively(dir)
        }
    }

    // --- Presets & Models ---

    @Test
    fun presetsContainFiveProvidersWithoutSecrets() {
        val presets = AiProviderPresets.presets()
        assertEquals(5, presets.size)
        assertEquals(5, presets.map { it.id }.distinct().size)
        assertEquals(
            setOf(
                AiApiProtocol.OPENAI_CHAT,
                AiApiProtocol.OPENAI_RESPONSES,
                AiApiProtocol.ANTHROPIC,
                AiApiProtocol.GEMINI,
            ),
            presets.map { it.protocol }.toSet(),
        )
        for (p in presets) {
            assertTrue(p.name.isNotBlank())
            assertTrue(p.models.isNotEmpty())
            assertTrue(p.defaultModel in p.models)
            val validated = validateBaseUrl(p.baseUrl)
            assertEquals("https", validated.scheme)
        }
    }

    @Test
    fun settingsHelpersAndProtocolLookup() {
        assertEquals(AiApiProtocol.OPENAI_CHAT, AiApiProtocol.fromId(null))
        assertEquals(AiApiProtocol.OPENAI_CHAT, AiApiProtocol.fromId("unknown"))
        assertEquals(AiApiProtocol.GEMINI, AiApiProtocol.fromId("gemini"))

        val p1 = AiProviderConfig("p1", "One", AiApiProtocol.OPENAI_CHAT, "https://example.com/v1", listOf("m1"), "m1")
        val p2 = AiProviderConfig("p2", "Two", AiApiProtocol.ANTHROPIC, "https://api.anthropic.com", listOf("c1"), "c1")
        val settings = AiSettings(providers = listOf(p1, p2), activeProviderId = "missing", activeModel = "")
        assertEquals(p1, settings.activeProvider())
        assertEquals("m1", settings.resolvedModel())
        assertEquals("override", settings.copy(activeModel = "override").resolvedModel())
        assertEquals(p2, settings.copy(activeProviderId = "p2").activeProvider())
        assertFalse(AiUsage().hasAny)
        assertTrue(AiUsage(truncated = true).hasAny)
    }

    // --- Keychain & Store ---

    @Test
    fun keychainKeyStoreRoundTripAndDelete() {
        val service = "com.xnotes.test.ai." + Uuids.random()
        val store = KeychainAiKeyStore(service)
        try {
            assertNull(store.get("p1"))
            store.set("p1", "sk-secret-alpha-12345")
            assertEquals("sk-secret-alpha-12345", KeychainAiKeyStore(service).get("p1"))
            store.set("p1", "sk-secret-beta-67890")
            assertEquals("sk-secret-beta-67890", store.get("p1"))
            store.set("p2", "sk-other-99999")
            assertEquals("sk-other-99999", store.get("p2"))
            store.delete("p1")
            assertNull(store.get("p1"))
            assertEquals("sk-other-99999", store.get("p2"))
            store.delete("nonexistent")
        } finally {
            store.delete("p1")
            store.delete("p2")
        }
    }

    @Test
    fun storeSettingsSessionsDeleteProviderAndNoKeyLeak() = withTempDir { dir ->
        val keys = MemoryKeyStore()
        val store = IosAiStore(KFiles.system, dir, keys)

        assertEquals(AiSettings(), store.loadSettings())
        assertTrue(store.loadSessions().isEmpty())

        val secret1 = "sk-super-secret-openai-999999"
        val secret2 = "sk-ant-secret-anthropic-888888"
        keys.set("p1", secret1)
        keys.set("p2", secret2)

        val p1 = AiProviderConfig(
            id = "p1",
            name = "OpenAI",
            protocol = AiApiProtocol.OPENAI_RESPONSES,
            baseUrl = "https://api.openai.com/v1",
            models = listOf("gpt-4.1", "o4-mini"),
            defaultModel = "gpt-4.1",
            thinkingFormat = "openai",
            maxTokens = 8192,
        )
        val p2 = AiProviderConfig(
            id = "p2",
            name = "Claude",
            protocol = AiApiProtocol.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            models = listOf("claude-sonnet-4-5"),
            defaultModel = "claude-sonnet-4-5",
            thinkingFormat = "auto",
            maxTokens = 4096,
        )
        val settings = AiSettings(
            providers = listOf(p1, p2),
            activeProviderId = "p1",
            activeModel = "o4-mini",
            thinkingEffort = "high",
            systemPrompt = "Be concise.\nUse plain text.",
            maxTokens = 6144,
        )
        store.saveSettings(settings)
        assertEquals(settings, store.loadSettings())

        val sessions = listOf(
            AiChatSession(
                id = "s1",
                title = "微积分问题",
                createdAtMs = 1700000000000L,
                updatedAtMs = 1700000005000L,
                turns = listOf(
                    AiTurn(
                        id = "t1",
                        role = "user",
                        text = "请解释这个积分",
                        imageCount = 2,
                        createdAtMs = 1700000001000L,
                    ),
                    AiTurn(
                        id = "t2",
                        role = "assistant",
                        text = "使用分部积分法……",
                        reasoning = "先观察被积函数结构",
                        usage = AiUsage(
                            inputTokens = 120,
                            outputTokens = 450,
                            totalTokens = 570,
                            truncated = true,
                            finishReason = "length",
                        ),
                        error = null,
                        createdAtMs = 1700000005000L,
                    ),
                    AiTurn(
                        id = "t3",
                        role = "assistant",
                        text = "",
                        error = "HTTP 429: Rate limit exceeded",
                        createdAtMs = 1700000006000L,
                    ),
                ),
            ),
        )
        store.saveSessions(sessions)
        assertEquals(sessions, store.loadSessions())

        // API keys must NEVER appear in plaintext JSON files
        val rawConfig = KFiles.system.read(dir / "config.json") { readUtf8() }
        val rawSessions = KFiles.system.read(dir / "sessions.json") { readUtf8() }
        assertFalse(secret1 in rawConfig)
        assertFalse(secret2 in rawConfig)
        assertFalse(secret1 in rawSessions)
        assertFalse(secret2 in rawSessions)

        // Delete active provider: removes from settings, updates activeProviderId, deletes from key store
        store.deleteProvider("p1")
        val afterDelete = store.loadSettings()
        assertEquals(listOf(p2), afterDelete.providers)
        assertEquals("p2", afterDelete.activeProviderId)
        assertEquals("", afterDelete.activeModel)
        assertEquals("claude-sonnet-4-5", afterDelete.resolvedModel())
        assertNull(keys.get("p1"))
        assertEquals(secret2, keys.get("p2"))
    }

    @Test
    fun storeCorruptedFilesFallBackSafely() = withTempDir { dir ->
        val store = IosAiStore(KFiles.system, dir, MemoryKeyStore())

        // Broken JSON
        KFiles.system.write(dir / "config.json") { writeUtf8("{not valid json") }
        KFiles.system.write(dir / "sessions.json") { writeUtf8("[{\"id\":") }
        assertEquals(AiSettings(), store.loadSettings())
        assertTrue(store.loadSessions().isEmpty())

        // Wrong root JSON types
        KFiles.system.write(dir / "config.json") { writeUtf8("[1,2,3]") }
        KFiles.system.write(dir / "sessions.json") { writeUtf8("\"hello\"") }
        assertEquals(AiSettings(), store.loadSettings())
        assertTrue(store.loadSessions().isEmpty())

        // Invalid UTF-8 bytes
        KFiles.system.write(dir / "config.json") { write(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) }
        KFiles.system.write(dir / "sessions.json") { write(byteArrayOf(0x80.toByte(), 0x81.toByte())) }
        assertEquals(AiSettings(), store.loadSettings())
        assertTrue(store.loadSessions().isEmpty())
    }

    // --- URL Validation & Normalization ---

    @Test
    fun urlValidationRejectsUnsafeSchemesAndAllowsHttpsAndLocalhost() {
        assertEquals("https://api.openai.com/v1", validateBaseUrl("  https://api.openai.com/v1///  ").normalizedBase)
        assertEquals("http://localhost:11434/v1", validateBaseUrl("http://localhost:11434/v1/").normalizedBase)
        assertEquals("http://127.0.0.1:8080", validateBaseUrl("http://127.0.0.1:8080/").normalizedBase)

        val rejected = listOf(
            "",
            "   ",
            "http://api.openai.com/v1",
            "http://192.168.1.5:11434/v1",
            "http://localhost.evil.com/v1",
            "ftp://api.openai.com/v1",
            "file:///etc/passwd",
            "https://user:pass@api.openai.com/v1",
            "https://api.openai.com/v1?key=123",
            "https://api.openai.com/v1#frag",
            "https://api.openai.com/v1\nHeader: bad",
            "https://api.openai.com:99999/v1",
        )
        for (url in rejected) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for: $url") {
                validateBaseUrl(url)
            }
        }
    }

    @Test
    fun endpointNormalizationAcrossAllFourProtocols() {
        // OPENAI_CHAT
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            resolveEndpointUrl(AiApiProtocol.OPENAI_CHAT, "https://api.openai.com/v1///"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            resolveEndpointUrl(AiApiProtocol.OPENAI_CHAT, "https://api.openai.com/v1/chat/completions/"),
        )
        assertEquals(
            "http://localhost:11434/v1/chat/completions",
            resolveEndpointUrl(AiApiProtocol.OPENAI_CHAT, "http://localhost:11434/v1"),
        )

        // OPENAI_RESPONSES
        assertEquals(
            "https://api.openai.com/v1/responses",
            resolveEndpointUrl(AiApiProtocol.OPENAI_RESPONSES, "https://api.openai.com/v1/"),
        )
        assertEquals(
            "https://api.openai.com/v1/responses",
            resolveEndpointUrl(AiApiProtocol.OPENAI_RESPONSES, "https://api.openai.com/v1/responses"),
        )

        // ANTHROPIC
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            resolveEndpointUrl(AiApiProtocol.ANTHROPIC, "https://api.anthropic.com"),
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            resolveEndpointUrl(AiApiProtocol.ANTHROPIC, "https://api.anthropic.com/v1/"),
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            resolveEndpointUrl(AiApiProtocol.ANTHROPIC, "https://api.anthropic.com/v1/messages"),
        )

        // GEMINI
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
            resolveEndpointUrl(AiApiProtocol.GEMINI, "https://generativelanguage.googleapis.com", "gemini-2.5-flash"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
            resolveEndpointUrl(AiApiProtocol.GEMINI, "https://generativelanguage.googleapis.com/v1beta/", "models/gemini-2.5-pro"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
            resolveEndpointUrl(AiApiProtocol.GEMINI, "https://generativelanguage.googleapis.com/v1beta/models", "gemini-2.5-pro"),
        )
    }

    // --- Request Construction ---

    @Test
    fun buildOpenAiChatRequestWithImagesAndThinkingFormats() {
        val messages = listOf(
            AiRequestMessage(
                role = "user",
                text = "What is in this diagram?",
                attachments = listOf(AiAttachment("image/png", "iVBORw0KGgo=", "page1")),
            ),
        )

        // OpenAI host -> max_completion_tokens + reasoning_effort
        val openai = AiProviderConfig("o", "OpenAI", AiApiProtocol.OPENAI_CHAT, "https://api.openai.com/v1", listOf("o4-mini"), "o4-mini")
        val reqOpenAi = buildRequest(openai, "sk-openai-12345678", "o4-mini", "System prompt", messages, thinkingEffort = "high", maxTokens = 2048)
        assertEquals("https://api.openai.com/v1/chat/completions", reqOpenAi.url)
        assertEquals("Bearer sk-openai-12345678", reqOpenAi.headers["Authorization"])
        val jsonOpenAi = parseAiJsonObject(reqOpenAi.body)!!
        assertEquals("o4-mini", jsonOpenAi.string("model"))
        assertEquals(true, jsonOpenAi.booleanOrNull("stream"))
        assertEquals(true, jsonOpenAi.objOrNull("stream_options")?.booleanOrNull("include_usage"))
        assertEquals(2048, jsonOpenAi.intOrNull("max_completion_tokens"))
        assertNull(jsonOpenAi.intOrNull("max_tokens"))
        assertEquals("high", jsonOpenAi.string("reasoning_effort"))
        val msgs = jsonOpenAi.arrayOrNull("messages")!!
        assertEquals(2, msgs.size)
        assertEquals("system", msgs.objOrNull(0)?.string("role"))
        assertEquals("System prompt", msgs.objOrNull(0)?.string("content"))
        val parts = msgs.objOrNull(1)?.arrayOrNull("content")!!
        assertEquals("text", parts.objOrNull(0)?.string("type"))
        assertEquals("image_url", parts.objOrNull(1)?.string("type"))
        assertEquals("data:image/png;base64,iVBORw0KGgo=", parts.objOrNull(1)?.objOrNull("image_url")?.string("url"))

        // DeepSeek auto-detection -> thinking.type = enabled / disabled
        val deepseek = AiProviderConfig("d", "DeepSeek", AiApiProtocol.OPENAI_CHAT, "https://api.deepseek.com/v1", listOf("deepseek-chat"), "deepseek-chat")
        val dsOn = parseAiJsonObject(buildRequest(deepseek, "sk-ds", "deepseek-chat", "", messages, thinkingEffort = "medium", maxTokens = 1024).body)!!
        assertEquals("enabled", dsOn.objOrNull("thinking")?.string("type"))
        assertEquals(1024, dsOn.intOrNull("max_tokens"))
        val dsOff = parseAiJsonObject(buildRequest(deepseek, "sk-ds", "deepseek-chat", "", messages, thinkingEffort = "off").body)!!
        assertEquals("disabled", dsOff.objOrNull("thinking")?.string("type"))

        // OpenRouter auto-detection -> reasoning.effort / reasoning.enabled=false
        val openrouter = AiProviderConfig("or", "OpenRouter", AiApiProtocol.OPENAI_CHAT, "https://openrouter.ai/api/v1", listOf("m"), "m")
        val orOn = parseAiJsonObject(buildRequest(openrouter, "sk-or", "m", "", messages, thinkingEffort = "low").body)!!
        assertEquals("low", orOn.objOrNull("reasoning")?.string("effort"))
        val orOff = parseAiJsonObject(buildRequest(openrouter, "sk-or", "m", "", messages, thinkingEffort = "off").body)!!
        assertEquals(false, orOff.objOrNull("reasoning")?.booleanOrNull("enabled"))

        // Qwen/DashScope auto-detection -> enable_thinking
        val qwen = AiProviderConfig("q", "Qwen", AiApiProtocol.OPENAI_CHAT, "https://dashscope.aliyuncs.com/compatible-mode/v1", listOf("qwen3"), "qwen3")
        val qOn = parseAiJsonObject(buildRequest(qwen, "sk-q", "qwen3", "", messages, thinkingEffort = "high").body)!!
        assertEquals(true, qOn.booleanOrNull("enable_thinking"))
        val qOff = parseAiJsonObject(buildRequest(qwen, "sk-q", "qwen3", "", messages, thinkingEffort = "off").body)!!
        assertEquals(false, qOff.booleanOrNull("enable_thinking"))

        // Empty effort -> no thinking field sent
        val def = parseAiJsonObject(buildRequest(openai, "sk-openai-12345678", "o4-mini", "", messages, thinkingEffort = "").body)!!
        assertFalse(def.has("reasoning_effort"))
    }

    @Test
    fun buildOpenAiResponsesRequest() {
        val provider = AiProviderConfig("r", "OpenAI", AiApiProtocol.OPENAI_RESPONSES, "https://api.openai.com/v1", listOf("gpt-4.1"), "gpt-4.1")
        val messages = listOf(
            AiRequestMessage("user", "Inspect", listOf(AiAttachment("image/jpeg", "AAAA"))),
            AiRequestMessage("assistant", "Looks good"),
            AiRequestMessage("user", "Explain further"),
        )
        val req = buildRequest(provider, "sk-resp-12345678", "gpt-4.1", "Study tutor", messages, thinkingEffort = "medium", maxTokens = 3000)
        assertEquals("https://api.openai.com/v1/responses", req.url)
        assertEquals("Bearer sk-resp-12345678", req.headers["Authorization"])
        val json = parseAiJsonObject(req.body)!!
        assertEquals("gpt-4.1", json.string("model"))
        assertEquals(true, json.booleanOrNull("stream"))
        assertEquals(false, json.booleanOrNull("store"))
        assertEquals(3000, json.intOrNull("max_output_tokens"))
        assertEquals("Study tutor", json.string("instructions"))
        assertEquals("medium", json.objOrNull("reasoning")?.string("effort"))
        val input = json.arrayOrNull("input")!!
        assertEquals(3, input.size)
        val firstParts = input.objOrNull(0)?.arrayOrNull("content")!!
        assertEquals("input_text", firstParts.objOrNull(0)?.string("type"))
        assertEquals("Inspect", firstParts.objOrNull(0)?.string("text"))
        assertEquals("input_image", firstParts.objOrNull(1)?.string("type"))
        assertEquals("data:image/jpeg;base64,AAAA", firstParts.objOrNull(1)?.string("image_url"))
        assertEquals("assistant", input.objOrNull(1)?.string("role"))
        assertEquals("Looks good", input.objOrNull(1)?.string("content"))

        val offJson = parseAiJsonObject(buildRequest(provider, "sk-resp-12345678", "gpt-4.1", "", messages, thinkingEffort = "off").body)!!
        assertEquals("none", offJson.objOrNull("reasoning")?.string("effort"))
    }

    @Test
    fun buildAnthropicRequest() {
        val provider = AiProviderConfig("a", "Anthropic", AiApiProtocol.ANTHROPIC, "https://api.anthropic.com", listOf("claude-sonnet-4-5"), "claude-sonnet-4-5")
        val messages = listOf(
            AiRequestMessage("user", "Check note", listOf(AiAttachment("image/png", "PNGDATA"))),
        )
        val req = buildRequest(provider, "sk-ant-12345678", "claude-sonnet-4-5", "Be clear", messages, thinkingEffort = "high", maxTokens = 4096)
        assertEquals("https://api.anthropic.com/v1/messages", req.url)
        assertEquals("sk-ant-12345678", req.headers["x-api-key"])
        assertEquals("2023-06-01", req.headers["anthropic-version"])
        val json = parseAiJsonObject(req.body)!!
        assertEquals("claude-sonnet-4-5", json.string("model"))
        assertEquals(true, json.booleanOrNull("stream"))
        assertEquals("Be clear", json.string("system"))
        val thinking = json.objOrNull("thinking")!!
        assertEquals("enabled", thinking.string("type"))
        val budget = thinking.intOrNull("budget_tokens")!!
        assertTrue(budget >= 1024)
        assertTrue(json.intOrNull("max_tokens")!! > budget)
        val content = json.arrayOrNull("messages")?.objOrNull(0)?.arrayOrNull("content")!!
        assertEquals("image", content.objOrNull(0)?.string("type"))
        assertEquals("base64", content.objOrNull(0)?.objOrNull("source")?.string("type"))
        assertEquals("image/png", content.objOrNull(0)?.objOrNull("source")?.string("media_type"))
        assertEquals("PNGDATA", content.objOrNull(0)?.objOrNull("source")?.string("data"))
        assertEquals("text", content.objOrNull(1)?.string("type"))
        assertEquals("Check note", content.objOrNull(1)?.string("text"))

        // effort = "off" omits thinking block
        val reqOff = parseAiJsonObject(buildRequest(provider, "sk-ant-12345678", "claude-sonnet-4-5", "", messages, thinkingEffort = "off", maxTokens = 2048).body)!!
        assertFalse(reqOff.has("thinking"))
        assertEquals(2048, reqOff.intOrNull("max_tokens"))
    }

    @Test
    fun buildGeminiRequestNeverPutsKeyInUrl() {
        val provider = AiProviderConfig("g", "Gemini", AiApiProtocol.GEMINI, "https://generativelanguage.googleapis.com", listOf("gemini-2.5-pro"), "gemini-2.5-pro")
        val secretKey = "AIzaSySecretKeyNeverInUrl123"
        val messages = listOf(
            AiRequestMessage("user", "Summarize", listOf(AiAttachment("image/png", "BASE64IMG"))),
            AiRequestMessage("assistant", "Summary..."),
        )
        val req = buildRequest(provider, secretKey, "gemini-2.5-pro", "Helpful", messages, thinkingEffort = "medium", maxTokens = 2048)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
            req.url,
        )
        assertFalse(secretKey in req.url)
        assertEquals(secretKey, req.headers["x-goog-api-key"])
        val json = parseAiJsonObject(req.body)!!
        assertEquals("Helpful", json.objOrNull("systemInstruction")?.arrayOrNull("parts")?.objOrNull(0)?.string("text"))
        val contents = json.arrayOrNull("contents")!!
        assertEquals("user", contents.objOrNull(0)?.string("role"))
        val userParts = contents.objOrNull(0)?.arrayOrNull("parts")!!
        assertEquals("Summarize", userParts.objOrNull(0)?.string("text"))
        assertEquals("image/png", userParts.objOrNull(1)?.objOrNull("inlineData")?.string("mimeType"))
        assertEquals("BASE64IMG", userParts.objOrNull(1)?.objOrNull("inlineData")?.string("data"))
        assertEquals("model", contents.objOrNull(1)?.string("role"))
        val genCfg = json.objOrNull("generationConfig")!!
        assertEquals(2048, genCfg.intOrNull("maxOutputTokens"))
        assertEquals(true, genCfg.objOrNull("thinkingConfig")?.booleanOrNull("includeThoughts"))
    }

    @Test
    fun clientStreamFailsImmediatelyForInvalidUrlWithoutNetwork() {
        val client = IosAiClient()
        val provider = AiProviderConfig("bad", "Bad", AiApiProtocol.OPENAI_CHAT, "http://insecure.example.com/v1", listOf("m"), "m")
        val events = mutableListOf<AiStreamEvent>()
        val handle = client.stream(provider, "sk-12345678", "m", "", listOf(AiRequestMessage("user", "hi"))) {
            events += it
        }
        handle.cancel()
        assertEquals(1, events.size)
        assertTrue(events[0] is AiStreamEvent.Failed)
    }

    // --- SSE Streaming Parsers ---

    @Test
    fun sseOpenAiChatChunkedUtf8ReasoningUsageAndTruncation() {
        val parser = AiSseParser(AiApiProtocol.OPENAI_CHAT)
        val sse = buildString {
            append(": keep-alive\r\n\r\n")
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"思考\"}}]}\r\n\r\n")
            append("data: {\"choices\":[{\"delta\":{\"reasoning\":\"一下\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"你好，世界！\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"继续\"},\"finish_reason\":\"length\"}]}\n\n")
            append("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":15,\"completion_tokens\":40,\"total_tokens\":55}}\n\n")
            append("data: [DONE]\n\n")
        }
        // Feed in 5-byte chunks to split multi-byte UTF-8 Chinese characters AND SSE delimiters across chunks!
        val allBytes = sse.encodeToByteArray()
        val events = mutableListOf<AiStreamEvent>()
        var offset = 0
        while (offset < allBytes.size) {
            val end = minOf(offset + 5, allBytes.size)
            events += parser.feed(allBytes.copyOfRange(offset, end))
            offset = end
        }
        events += parser.finish()

        val reasoning = events.filterIsInstance<AiStreamEvent.ReasoningDelta>().joinToString("") { it.delta }
        val text = events.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.delta }
        val dones = events.filterIsInstance<AiStreamEvent.Done>()
        assertEquals("思考一下", reasoning)
        assertEquals("你好，世界！继续", text)
        assertEquals(1, dones.size)
        val usage = dones.single().usage!!
        assertEquals(15, usage.inputTokens)
        assertEquals(40, usage.outputTokens)
        assertEquals(55, usage.totalTokens)
        assertTrue(usage.truncated)
        assertEquals("length", usage.finishReason)
    }

    @Test
    fun sseOpenAiResponsesReasoningTextIncompleteAndCompleted() {
        val parser = AiSseParser(AiApiProtocol.OPENAI_RESPONSES)
        val stream = """
            event: response.reasoning_summary_text.delta
            data: {"type":"response.reasoning_summary_text.delta","delta":"Step 1. "}

            event: response.output_text.delta
            data: {"type":"response.output_text.delta","delta":"Answer: "}

            event: response.output_text.delta
            data: {"type":"response.output_text.delta","delta":"42"}

            event: response.incomplete
            data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"usage":{"input_tokens":30,"output_tokens":100,"total_tokens":130}}}

        """.trimIndent() + "\n\n"

        val events = mutableListOf<AiStreamEvent>()
        // Split every 13 chars
        var i = 0
        while (i < stream.length) {
            events += parser.feed(stream.substring(i, minOf(i + 13, stream.length)))
            i += 13
        }
        events += parser.finish()

        assertEquals("Step 1. ", events.filterIsInstance<AiStreamEvent.ReasoningDelta>().joinToString("") { it.delta })
        assertEquals("Answer: 42", events.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.delta })
        val done = events.filterIsInstance<AiStreamEvent.Done>().single()
        assertEquals(30, done.usage?.inputTokens)
        assertEquals(100, done.usage?.outputTokens)
        assertEquals(130, done.usage?.totalTokens)
        assertEquals(true, done.usage?.truncated)
        assertEquals("max_output_tokens", done.usage?.finishReason)

        // Also test response.completed (non-truncated)
        val p2 = AiSseParser(AiApiProtocol.OPENAI_RESPONSES)
        val e2 = p2.feed(
            "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}\n\n"
        ) + p2.finish()
        val d2 = e2.filterIsInstance<AiStreamEvent.Done>().single()
        assertEquals(15, d2.usage?.totalTokens)
        assertEquals(false, d2.usage?.truncated)
        assertEquals("completed", d2.usage?.finishReason)
    }

    @Test
    fun sseAnthropicThinkingTextUsageAndMaxTokens() {
        val parser = AiSseParser(AiApiProtocol.ANTHROPIC)
        val chunks = listOf(
            "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":88,\"output_tokens\":1}}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Let me think\"}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello \"}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Claude\"}}\n\n",
            "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":256}}\n\n",
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n",
        )
        val events = chunks.flatMap { parser.feed(it) } + parser.finish()
        assertEquals("Let me think", events.filterIsInstance<AiStreamEvent.ReasoningDelta>().joinToString("") { it.delta })
        assertEquals("Hello Claude", events.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.delta })
        val done = events.filterIsInstance<AiStreamEvent.Done>().single()
        assertEquals(88, done.usage?.inputTokens)
        assertEquals(256, done.usage?.outputTokens)
        assertEquals(344, done.usage?.totalTokens)
        assertEquals(true, done.usage?.truncated)
        assertEquals("max_tokens", done.usage?.finishReason)
    }

    @Test
    fun sseGeminiThoughtTextUsageAndMaxTokens() {
        val parser = AiSseParser(AiApiProtocol.GEMINI)
        val raw = buildString {
            append("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Drafting...\",\"thought\":true}]}}]}\n\n")
            append("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Final \"},{\"text\":\"answer.\"}]},\"finishReason\":\"MAX_TOKENS\"}],\"usageMetadata\":{\"promptTokenCount\":42,\"candidatesTokenCount\":128,\"totalTokenCount\":170}}\n\n")
        }
        val events = parser.feed(raw.substring(0, 50)) + parser.feed(raw.substring(50)) + parser.finish()
        assertEquals("Drafting...", events.filterIsInstance<AiStreamEvent.ReasoningDelta>().joinToString("") { it.delta })
        assertEquals("Final answer.", events.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.delta })
        val done = events.filterIsInstance<AiStreamEvent.Done>().single()
        assertEquals(42, done.usage?.inputTokens)
        assertEquals(128, done.usage?.outputTokens)
        assertEquals(170, done.usage?.totalTokens)
        assertEquals(true, done.usage?.truncated)
        assertEquals("MAX_TOKENS", done.usage?.finishReason)
    }

    @Test
    fun httpErrorJsonParsingAndSecretMasking() {
        val key = "sk-secret-token-1234567890"
        val openAiErr = """{"error":{"message":"Incorrect API key provided: $key","type":"invalid_request_error"}}"""
        assertEquals(
            "HTTP 401: Incorrect API key provided: ***",
            parseHttpErrorMessage(401, openAiErr, listOf(key)),
        )

        val anthropicErr = """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""
        assertEquals("HTTP 529: Overloaded", parseHttpErrorMessage(529, anthropicErr))

        val geminiArrayErr = """[{"error":{"code":400,"message":"API key not valid."}}]"""
        assertEquals("HTTP 400: API key not valid.", parseHttpErrorMessage(400, geminiArrayErr))

        val htmlErr = "<html><body>502 Bad Gateway</body></html>"
        assertEquals("HTTP 502", parseHttpErrorMessage(502, htmlErr))

        // Inline SSE stream error masks secret too
        val parser = AiSseParser(AiApiProtocol.OPENAI_CHAT, secrets = listOf(key))
        val events = parser.feed("data: {\"error\":{\"message\":\"Bad key $key\"}}\n\n") + parser.finish()
        val failed = events.filterIsInstance<AiStreamEvent.Failed>().single()
        assertEquals("Bad key ***", failed.message)
        assertFalse(key in failed.message)
    }
}
