@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.ai

import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import kotlinx.cinterop.*
import okio.Buffer
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.*
import platform.darwin.NSObject

data class AiRequestMessage(
    val role: String, // "user" | "assistant"
    val text: String,
    val attachments: List<AiAttachment> = emptyList(),
    val calls: List<AiToolCall> = emptyList(),
    val callId: String? = null,
    val reasoning: String = "",
    val reasoningItems: List<String> = emptyList(),
)

sealed interface AiStreamEvent {
    data class TextDelta(val delta: String) : AiStreamEvent
    data class ReasoningDelta(val delta: String) : AiStreamEvent
    data class Done(
        val usage: AiUsage?,
        val calls: List<AiToolCall> = emptyList(),
        val reasoningItems: List<String> = emptyList(),
    ) : AiStreamEvent
    data class Failed(val message: String, val httpStatus: Int? = null) : AiStreamEvent
}

interface AiCallHandle {
    fun cancel()
}

internal data class ValidatedBaseUrl(
    val scheme: String,
    val host: String,
    val normalizedBase: String,
)

internal enum class JsonPost(val limit: Int, val timeoutSeconds: Double) {
    SEARCH(4 * 1024 * 1024, 120.0),
    COVER_IMAGE(AiImageSpec.MAX_RESPONSE, 240.0),
}

internal data class AiPreparedRequest(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
)

private val AUTHORITY_REGEX = Regex("""^(?:\[[0-9a-fA-F:.]+]|[A-Za-z0-9.-]+)(?::([0-9]{1,5}))?$""")
private const val ERROR_DETAIL_MAX = 300
private const val ERROR_BODY_CAP = 65536
private const val MODELS_BODY_CAP = 4 * 1024 * 1024
private const val ANTHROPIC_VERSION = "2023-06-01"

internal fun validateBaseUrl(raw: String): ValidatedBaseUrl {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "Base URL must not be empty" }
    require(trimmed.none { it <= ' ' || it == '\\' || it == '\u007F' }) { "Base URL contains invalid characters" }
    require('?' !in trimmed && '#' !in trimmed) { "Base URL must not contain query or fragment" }
    val sep = trimmed.indexOf("://")
    require(sep > 0) { "Base URL must include scheme (https:// or http://localhost)" }
    val scheme = trimmed.substring(0, sep).lowercase()
    require(scheme == "https" || scheme == "http") { "Unsupported URL scheme: $scheme" }
    val rest = trimmed.substring(sep + 3)
    val slashIdx = rest.indexOf('/')
    val authority = if (slashIdx < 0) rest else rest.substring(0, slashIdx)
    val path = if (slashIdx < 0) "" else rest.substring(slashIdx)
    require(authority.isNotEmpty() && '@' !in authority) { "Base URL has invalid host" }
    val match = AUTHORITY_REGEX.matchEntire(authority) ?: throw IllegalArgumentException("Base URL has invalid host")
    val portStr = match.groupValues[1]
    if (portStr.isNotEmpty()) {
        val port = portStr.toIntOrNull()
        require(port != null && port in 1..65535) { "Base URL has invalid port" }
    }
    val host = if (authority.startsWith('[')) {
        authority.substring(0, authority.indexOf(']') + 1).lowercase()
    } else {
        authority.substringBefore(':').lowercase()
    }
    require(host.isNotEmpty() && !host.startsWith('.') && !host.endsWith('.') && ".." !in host) {
        "Base URL has invalid host"
    }
    if (scheme == "http") {
        require(host == "localhost" || host == "127.0.0.1" || host == "[::1]") {
            "Plain HTTP is only allowed for localhost or 127.0.0.1"
        }
    }
    val cleanPath = path.trimEnd('/')
    return ValidatedBaseUrl(scheme, host, "$scheme://$authority$cleanPath")
}

private fun percentEncodePathSegment(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val n = byte.toInt() and 0xFF
        val c = n.toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_.~:") {
            append(c)
        } else {
            append('%')
            append("0123456789ABCDEF"[n ushr 4])
            append("0123456789ABCDEF"[n and 0x0F])
        }
    }
}

internal fun resolveEndpointUrl(protocol: AiApiProtocol, baseUrl: String, model: String = ""): String {
    val base = validateBaseUrl(baseUrl).normalizedBase
    return when (protocol) {
        AiApiProtocol.OPENAI_CHAT -> {
            if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        }
        AiApiProtocol.OPENAI_RESPONSES -> {
            if (base.endsWith("/responses")) base else "$base/responses"
        }
        AiApiProtocol.ANTHROPIC -> when {
            base.endsWith("/v1/messages") || base.endsWith("/messages") -> base
            base.endsWith("/v1") -> "$base/messages"
            else -> "$base/v1/messages"
        }
        AiApiProtocol.GEMINI -> {
            val cleanModel = model.trim().removePrefix("models/")
            require(cleanModel.isNotEmpty()) { "Model must not be empty" }
            require(cleanModel.none { it <= ' ' || it == '?' || it == '#' || it == '/' }) {
                "Invalid Gemini model name"
            }
            val encodedModel = percentEncodePathSegment(cleanModel)
            when {
                base.endsWith(":streamGenerateContent") -> "$base?alt=sse"
                base.endsWith("/v1beta/models") || base.endsWith("/v1/models") ->
                    "$base/$encodedModel:streamGenerateContent?alt=sse"
                base.endsWith("/v1beta") || base.endsWith("/v1") ->
                    "$base/models/$encodedModel:streamGenerateContent?alt=sse"
                else -> "$base/v1beta/models/$encodedModel:streamGenerateContent?alt=sse"
            }
        }
    }
}

internal fun resolveModelsUrl(protocol: AiApiProtocol, baseUrl: String): String {
    val base = validateBaseUrl(baseUrl).normalizedBase
    return when (protocol) {
        AiApiProtocol.OPENAI_CHAT, AiApiProtocol.OPENAI_RESPONSES -> {
            val stripped = base.removeSuffix("/chat/completions").removeSuffix("/responses")
            if (stripped.endsWith("/models")) stripped else "$stripped/models"
        }
        AiApiProtocol.ANTHROPIC -> when {
            base.endsWith("/v1/models") || base.endsWith("/models") -> base
            base.endsWith("/v1/messages") || base.endsWith("/messages") -> base.removeSuffix("/messages") + "/models"
            base.endsWith("/v1") -> "$base/models"
            else -> "$base/v1/models"
        }
        AiApiProtocol.GEMINI -> when {
            base.endsWith("/v1beta/models") || base.endsWith("/v1/models") -> base
            base.endsWith("/v1beta") || base.endsWith("/v1") -> "$base/models"
            else -> "$base/v1beta/models"
        }
    }
}

internal fun buildModelsRequest(provider: AiProviderConfig, apiKey: String): AiPreparedRequest {
    val url = resolveModelsUrl(provider.protocol, provider.baseUrl)
    val cleanKey = apiKey.trim()
    require('\n' !in cleanKey && '\r' !in cleanKey) { "API key contains invalid characters" }
    val headers = linkedMapOf("Accept" to "application/json")
    when (provider.protocol) {
        AiApiProtocol.OPENAI_CHAT, AiApiProtocol.OPENAI_RESPONSES -> {
            if (cleanKey.isNotEmpty()) headers["Authorization"] = "Bearer $cleanKey"
        }
        AiApiProtocol.ANTHROPIC -> {
            if (cleanKey.isNotEmpty()) headers["x-api-key"] = cleanKey
            headers["anthropic-version"] = ANTHROPIC_VERSION
        }
        AiApiProtocol.GEMINI -> {
            if (cleanKey.isNotEmpty()) headers["x-goog-api-key"] = cleanKey
        }
    }
    return AiPreparedRequest(url = url, headers = headers, body = "")
}

internal fun parseModelsResponse(protocol: AiApiProtocol, body: String): List<String> {
    val root = parseAiJsonObject(body)
        ?: throw IllegalStateException("Invalid models response")
    val raw = when (protocol) {
        AiApiProtocol.OPENAI_CHAT, AiApiProtocol.OPENAI_RESPONSES, AiApiProtocol.ANTHROPIC -> {
            val data = root.arrayOrNull("data")
                ?: throw IllegalStateException("Invalid models response: missing data")
            buildList {
                for (i in 0 until data.size) {
                    val id = data.objOrNull(i)?.stringOrNull("id")?.trim()
                    if (!id.isNullOrEmpty() && id.length <= 200) add(id)
                }
            }
        }
        AiApiProtocol.GEMINI -> {
            val models = root.arrayOrNull("models")
                ?: throw IllegalStateException("Invalid models response: missing models")
            buildList {
                for (i in 0 until models.size) {
                    val name = models.objOrNull(i)?.stringOrNull("name")?.trim()?.removePrefix("models/")?.trim()
                    if (!name.isNullOrEmpty() && name.length <= 200) add(name)
                }
            }
        }
    }
    return raw.distinct().sortedBy { it.lowercase() }.take(2000)
}

internal fun resolveThinkingFormat(format: String, baseUrl: String): String =
    IosAiThinking.resolve(format, baseUrl)

internal fun maskAiSecrets(text: String, secrets: Collection<String>): String {
    var masked = text
    val targets = secrets.map(String::trim).filter(String::isNotEmpty).distinct().sortedByDescending { it.length }
    for (secret in targets) {
        masked = masked.replace(secret, "***")
    }
    return masked
}

internal fun parseHttpErrorMessage(status: Int?, body: String, secrets: Collection<String> = emptyList()): String {
    val detail = extractProviderErrorDetail(body, secrets)
    return when {
        status != null && detail.isNotEmpty() -> "HTTP $status: $detail"
        status != null -> "HTTP $status"
        detail.isNotEmpty() -> detail
        else -> "Request failed"
    }
}

private fun extractProviderErrorDetail(body: String, secrets: Collection<String>): String {
    if (body.isBlank()) return ""
    val root = runCatching { parseAiJson(body) }.getOrNull() ?: return ""
    val obj = when (root) {
        is AiJsonObject -> root
        is AiJsonArray -> root.objOrNull(0)
        else -> null
    } ?: return ""
    val errorVal = obj.opt("error")
    val raw = when (errorVal) {
        is AiJsonObject -> errorVal.stringOrNull("message")
            ?: errorVal.stringOrNull("detail")
            ?: errorVal.stringOrNull("type")
        is String -> errorVal
        else -> null
    } ?: obj.stringOrNull("message") ?: obj.stringOrNull("detail") ?: return ""
    val cleaned = maskAiSecrets(raw, secrets).replace(Regex("\\s+"), " ").trim()
    return if (cleaned.length <= ERROR_DETAIL_MAX) cleaned else cleaned.take(ERROR_DETAIL_MAX - 1) + "…"
}

internal fun buildRequest(
    provider: AiProviderConfig,
    apiKey: String,
    model: String,
    systemPrompt: String,
    messages: List<AiRequestMessage>,
    thinkingEffort: String = "",
    maxTokens: Int = provider.maxTokens,
    tools: Set<AiTool> = emptySet(),
    finishWithoutTools: Boolean = false,
): AiPreparedRequest {
    val validated = validateBaseUrl(provider.baseUrl)
    val cleanModel = model.trim()
    require(cleanModel.isNotEmpty()) { "Model must not be empty" }
    val cleanKey = apiKey.trim()
    require('\n' !in cleanKey && '\r' !in cleanKey) { "API key contains invalid characters" }
    require(messages.isNotEmpty()) { "Messages must not be empty" }

    val url = resolveEndpointUrl(provider.protocol, provider.baseUrl, cleanModel)
    val effectiveTokens = maxTokens.coerceAtLeast(1)
    val rawEffort = thinkingEffort.trim()
    val effort = rawEffort.lowercase()

    val headers = linkedMapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
    )
    when (provider.protocol) {
        AiApiProtocol.OPENAI_CHAT, AiApiProtocol.OPENAI_RESPONSES -> {
            if (cleanKey.isNotEmpty()) headers["Authorization"] = "Bearer $cleanKey"
        }
        AiApiProtocol.ANTHROPIC -> {
            if (cleanKey.isNotEmpty()) headers["x-api-key"] = cleanKey
            headers["anthropic-version"] = ANTHROPIC_VERSION
        }
        AiApiProtocol.GEMINI -> {
            if (cleanKey.isNotEmpty()) headers["x-goog-api-key"] = cleanKey
        }
    }

    val body = when (provider.protocol) {
        AiApiProtocol.OPENAI_CHAT -> buildOpenAiChatBody(
            tools = tools,
            finishWithoutTools = finishWithoutTools,
            provider = provider,
            host = validated.host,
            model = cleanModel,
            systemPrompt = systemPrompt,
            messages = messages,
            effort = rawEffort,
            maxTokens = effectiveTokens,
        )
        AiApiProtocol.OPENAI_RESPONSES -> buildOpenAiResponsesBody(
            tools = tools,
            finishWithoutTools = finishWithoutTools,
            model = cleanModel,
            systemPrompt = systemPrompt,
            messages = messages,
            effort = effort,
            maxTokens = effectiveTokens,
        )
        AiApiProtocol.ANTHROPIC -> buildAnthropicBody(
            model = cleanModel,
            systemPrompt = systemPrompt,
            messages = messages,
            effort = effort,
            maxTokens = effectiveTokens,
        )
        AiApiProtocol.GEMINI -> buildGeminiBody(
            systemPrompt = systemPrompt,
            messages = messages,
            effort = effort,
            maxTokens = effectiveTokens,
        )
    }

    return AiPreparedRequest(url = url, headers = headers, body = body)
}

private fun buildOpenAiChatBody(
    tools: Set<AiTool>,
    finishWithoutTools: Boolean,
    provider: AiProviderConfig,
    host: String,
    model: String,
    systemPrompt: String,
    messages: List<AiRequestMessage>,
    effort: String,
    maxTokens: Int,
): String {
    val out = AiJsonBuilder().beginObject()
        .name("model").value(model)
        .name("stream").value(true)
        .name("stream_options").beginObject().name("include_usage").value(true).endObject()

    val overrideTokenField = provider.tokenFieldFor(model).trim()
    val tokenField = when (overrideTokenField) {
        "" -> if (host == "api.openai.com") "max_completion_tokens" else "max_tokens"
        "max_tokens", "max_completion_tokens" -> overrideTokenField
        else -> throw IllegalArgumentException("Invalid tokenField: '$overrideTokenField'")
    }
    out.name(tokenField).value(maxTokens)

    out.functions(tools, finishWithoutTools, responses = false)
    out.name("messages").beginArray()
    val sys = systemPrompt.trim()
    if (sys.isNotEmpty()) {
        out.beginObject().name("role").value("system").name("content").value(sys).endObject()
    }
    for (msg in messages) {
        out.beginObject().name("role").value(msg.role)
        out.chatCalls(msg)
        if (msg.attachments.isEmpty()) {
            out.name("content").value(msg.text)
        } else {
            out.name("content").beginArray()
            if (msg.text.isNotEmpty()) {
                out.beginObject().name("type").value("text").name("text").value(msg.text).endObject()
            }
            for (att in msg.attachments) {
                val mime = att.mimeType.ifBlank { "image/png" }
                out.beginObject()
                    .name("type").value("image_url")
                    .name("image_url").beginObject()
                    .name("url").value("data:$mime;base64,${att.base64Data}")
                    .endObject()
                    .endObject()
            }
            out.endArray()
        }
        out.endObject()
    }
    out.endArray()

    if (effort.isNotEmpty()) {
        val customLevels = provider.levelsFor(model)
        if (customLevels != null) {
            val lower = effort.lowercase()
            val payloadJson = customLevels[effort]
                ?: customLevels[lower]
                ?: customLevels.entries.firstOrNull { it.key.equals(effort, ignoreCase = true) }?.value
            if (payloadJson != null) {
                val payload = IosAiThinking.validatePayload(effort, payloadJson)
                for ((k, v) in payload.fields) {
                    out.name(k).writeAny(v)
                }
            }
        } else {
            val lower = effort.lowercase()
            val format = resolveThinkingFormat(provider.thinkingFormat, provider.baseUrl)
            val enabled = lower != "off"
            when (format) {
                "deepseek" -> out.name("thinking").beginObject()
                    .name("type").value(if (enabled) "enabled" else "disabled")
                    .endObject()
                "qwen" -> out.name("enable_thinking").value(enabled)
                "openrouter" -> {
                    out.name("reasoning").beginObject()
                    if (enabled) out.name("effort").value(lower) else out.name("enabled").value(false)
                    out.endObject()
                }
                else -> out.name("reasoning_effort").value(if (enabled) lower else "none")
            }
        }
    }

    return out.endObject().toString()
}

private fun buildOpenAiResponsesBody(
    tools: Set<AiTool>,
    finishWithoutTools: Boolean,
    model: String,
    systemPrompt: String,
    messages: List<AiRequestMessage>,
    effort: String,
    maxTokens: Int,
): String {
    val out = AiJsonBuilder().beginObject()
        .name("model").value(model)
        .name("stream").value(true)
        .name("store").value(false)
        .name("max_output_tokens").value(maxTokens)

    val sys = systemPrompt.trim()
    if (sys.isNotEmpty()) {
        out.name("instructions").value(sys)
    }

    out.functions(tools, finishWithoutTools, responses = true)
    out.name("input").beginArray()
    for (msg in messages) {
        if (out.responseCalls(msg)) continue
        if (msg.role == "assistant") {
            out.beginObject()
                .name("role").value("assistant")
                .name("content").value(msg.text)
                .endObject()
        } else {
            out.beginObject()
                .name("role").value(msg.role)
                .name("content").beginArray()
            if (msg.text.isNotEmpty() || msg.attachments.isEmpty()) {
                out.beginObject().name("type").value("input_text").name("text").value(msg.text).endObject()
            }
            for (att in msg.attachments) {
                val mime = att.mimeType.ifBlank { "image/png" }
                out.beginObject()
                    .name("type").value("input_image")
                    .name("image_url").value("data:$mime;base64,${att.base64Data}")
                    .endObject()
            }
            out.endArray().endObject()
        }
    }
    out.endArray()

    if (effort.isNotEmpty()) {
        val mapped = if (effort == "off") "none" else effort
        out.name("reasoning").beginObject().name("effort").value(mapped).endObject()
    }

    return out.endObject().toString()
}

private fun buildAnthropicBody(
    model: String,
    systemPrompt: String,
    messages: List<AiRequestMessage>,
    effort: String,
    maxTokens: Int,
): String {
    val thinkingBudget = if (effort.isNotEmpty() && effort != "off") {
        when (effort) {
            "minimal", "low" -> 1024
            "medium" -> 2048
            "high" -> 4096
            "xhigh" -> 8192
            else -> 2048
        }
    } else null

    val effectiveMaxTokens = if (thinkingBudget != null && maxTokens <= thinkingBudget) {
        thinkingBudget + 1024
    } else {
        maxTokens
    }

    val out = AiJsonBuilder().beginObject()
        .name("model").value(model)
        .name("stream").value(true)
        .name("max_tokens").value(effectiveMaxTokens)

    val sys = systemPrompt.trim()
    if (sys.isNotEmpty()) {
        out.name("system").value(sys)
    }

    if (thinkingBudget != null) {
        out.name("thinking").beginObject()
            .name("type").value("enabled")
            .name("budget_tokens").value(thinkingBudget)
            .endObject()
    }

    out.name("messages").beginArray()
    for (msg in messages) {
        out.beginObject().name("role").value(msg.role)
        if (msg.attachments.isEmpty()) {
            out.name("content").value(msg.text)
        } else {
            out.name("content").beginArray()
            for (att in msg.attachments) {
                val mime = att.mimeType.ifBlank { "image/png" }
                out.beginObject()
                    .name("type").value("image")
                    .name("source").beginObject()
                    .name("type").value("base64")
                    .name("media_type").value(mime)
                    .name("data").value(att.base64Data)
                    .endObject()
                    .endObject()
            }
            if (msg.text.isNotEmpty()) {
                out.beginObject().name("type").value("text").name("text").value(msg.text).endObject()
            }
            out.endArray()
        }
        out.endObject()
    }
    out.endArray()

    return out.endObject().toString()
}

private fun buildGeminiBody(
    systemPrompt: String,
    messages: List<AiRequestMessage>,
    effort: String,
    maxTokens: Int,
): String {
    val out = AiJsonBuilder().beginObject()

    val sys = systemPrompt.trim()
    if (sys.isNotEmpty()) {
        out.name("systemInstruction").beginObject()
            .name("parts").beginArray()
            .beginObject().name("text").value(sys).endObject()
            .endArray()
            .endObject()
    }

    out.name("contents").beginArray()
    for (msg in messages) {
        val role = if (msg.role == "assistant") "model" else "user"
        out.beginObject()
            .name("role").value(role)
            .name("parts").beginArray()
        if (msg.text.isNotEmpty() || msg.attachments.isEmpty()) {
            out.beginObject().name("text").value(msg.text).endObject()
        }
        for (att in msg.attachments) {
            val mime = att.mimeType.ifBlank { "image/png" }
            out.beginObject()
                .name("inlineData").beginObject()
                .name("mimeType").value(mime)
                .name("data").value(att.base64Data)
                .endObject()
                .endObject()
        }
        out.endArray().endObject()
    }
    out.endArray()

    out.name("generationConfig").beginObject()
        .name("maxOutputTokens").value(maxTokens)
    if (effort.isNotEmpty()) {
        out.name("thinkingConfig").beginObject()
        when (effort) {
            "off" -> out.name("thinkingBudget").value(0)
            "minimal", "low" -> out.name("thinkingBudget").value(1024).name("includeThoughts").value(true)
            "medium" -> out.name("thinkingBudget").value(4096).name("includeThoughts").value(true)
            "high", "xhigh" -> out.name("thinkingBudget").value(8192).name("includeThoughts").value(true)
            else -> out.name("includeThoughts").value(true)
        }
        out.endObject()
    }
    out.endObject()

    return out.endObject().toString()
}

// --- Incremental SSE byte framer & protocol parser ---

internal data class SseFrame(val event: String?, val data: String)

internal class AiSseParser(
    private val protocol: AiApiProtocol,
    private val secrets: List<String> = emptyList(),
) {
    private val byteBuffer = Buffer()
    private var currentEvent: String? = null
    private val dataLines = mutableListOf<String>()

    private var inputTokens: Int? = null
    private var outputTokens: Int? = null
    private var totalTokens: Int? = null
    private var truncated: Boolean = false
    private var finishReason: String? = null
    private var terminated: Boolean = false
    private val fragments = ToolFragments()

    fun feed(chunk: String): List<AiStreamEvent> = feed(chunk.encodeToByteArray())

    fun feed(bytes: ByteArray): List<AiStreamEvent> {
        if (terminated || bytes.isEmpty()) return emptyList()
        byteBuffer.write(bytes)
        val events = mutableListOf<AiStreamEvent>()
        while (!terminated) {
            val nl = byteBuffer.indexOf('\n'.code.toByte())
            if (nl < 0L) break
            val line = readUtf8Line(nl)
            processLine(line, events)
        }
        return events
    }

    fun finish(): List<AiStreamEvent> {
        if (terminated) return emptyList()
        val events = mutableListOf<AiStreamEvent>()
        if (byteBuffer.size > 0L) {
            val remaining = byteBuffer.readUtf8().trimEnd('\r')
            processLine(remaining, events)
        }
        flushFrame(events)
        if (!terminated) {
            terminated = true
            events += fragments.done(buildUsage())
        }
        return events
    }

    private fun readUtf8Line(newlineOffset: Long): String {
        val raw = byteBuffer.readUtf8(newlineOffset)
        byteBuffer.skip(1L) // skip '\n'
        return if (raw.endsWith('\r')) raw.dropLast(1) else raw
    }

    private fun processLine(line: String, out: MutableList<AiStreamEvent>) {
        if (line.isEmpty()) {
            flushFrame(out)
            return
        }
        if (line.startsWith(':')) return // SSE comment / keep-alive
        when {
            line.startsWith("event:") -> {
                currentEvent = line.substring(6).trim().ifEmpty { null }
            }
            line.startsWith("data:") -> {
                val rest = line.substring(5)
                dataLines += if (rest.startsWith(' ')) rest.substring(1) else rest
            }
        }
    }

    private fun flushFrame(out: MutableList<AiStreamEvent>) {
        if (dataLines.isEmpty()) {
            currentEvent = null
            return
        }
        val frame = SseFrame(currentEvent, dataLines.joinToString("\n"))
        currentEvent = null
        dataLines.clear()
        if (!terminated) handleFrame(frame, out)
    }

    private fun handleFrame(frame: SseFrame, out: MutableList<AiStreamEvent>) {
        val trimmedData = frame.data.trim()
        if (trimmedData.isEmpty()) return
        if (trimmedData == "[DONE]") {
            terminated = true
            out += fragments.done(buildUsage())
            return
        }
        val json = parseAiJsonObject(trimmedData) ?: return
        when (protocol) {
            AiApiProtocol.OPENAI_CHAT -> handleOpenAiChat(json, out)
            AiApiProtocol.OPENAI_RESPONSES -> handleOpenAiResponses(frame.event, json, out)
            AiApiProtocol.ANTHROPIC -> handleAnthropic(frame.event, json, out)
            AiApiProtocol.GEMINI -> handleGemini(json, out)
        }
    }

    private fun handleOpenAiChat(json: AiJsonObject, out: MutableList<AiStreamEvent>) {
        if (json.has("error") && json.opt("error") != null) {
            failFromJson(json, out)
            return
        }
        json.objOrNull("usage")?.let { u ->
            u.intOrNull("prompt_tokens")?.let { inputTokens = it }
            u.intOrNull("completion_tokens")?.let { outputTokens = it }
            u.intOrNull("total_tokens")?.let { totalTokens = it }
        }
        val choice = json.arrayOrNull("choices")?.objOrNull(0) ?: return
        choice.stringOrNull("finish_reason")?.takeIf { it.isNotEmpty() }?.let { reason ->
            finishReason = reason
            if (reason == "length") truncated = true
        }
        val delta = choice.objOrNull("delta") ?: return
        delta.arrayOrNull("tool_calls")?.let(fragments::chat)
        val reasoning = delta.stringOrNull("reasoning_content") ?: delta.stringOrNull("reasoning")
        if (!reasoning.isNullOrEmpty()) {
            out += AiStreamEvent.ReasoningDelta(reasoning)
        }
        val content = delta.stringOrNull("content")
        if (!content.isNullOrEmpty()) {
            out += AiStreamEvent.TextDelta(content)
        }
    }

    private fun handleOpenAiResponses(eventName: String?, json: AiJsonObject, out: MutableList<AiStreamEvent>) {
        val type = json.stringOrNull("type") ?: eventName.orEmpty()
        when (type) {
            "response.output_item.done" -> json.objOrNull("item")?.let(fragments::output)
            "response.output_text.delta" -> {
                val delta = json.stringOrNull("delta").orEmpty()
                if (delta.isNotEmpty()) out += AiStreamEvent.TextDelta(delta)
            }
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                val delta = json.stringOrNull("delta").orEmpty()
                if (delta.isNotEmpty()) out += AiStreamEvent.ReasoningDelta(delta)
            }
            "response.completed", "response.incomplete" -> {
                val response = json.objOrNull("response")
                response?.objOrNull("usage")?.let { u ->
                    u.intOrNull("input_tokens")?.let { inputTokens = it }
                    u.intOrNull("output_tokens")?.let { outputTokens = it }
                    u.intOrNull("total_tokens")?.let { totalTokens = it }
                }
                val incompleteReason = response?.objOrNull("incomplete_details")?.stringOrNull("reason")
                val status = response?.stringOrNull("status")
                when {
                    !incompleteReason.isNullOrEmpty() -> {
                        finishReason = incompleteReason
                        if (incompleteReason == "max_output_tokens") truncated = true
                    }
                    type == "response.incomplete" -> {
                        finishReason = "incomplete"
                        truncated = true
                    }
                    !status.isNullOrEmpty() -> finishReason = status
                }
                terminated = true
                out += fragments.done(buildUsage())
            }
            "response.failed" -> {
                val errorObj = json.objOrNull("response")?.objOrNull("error")
                val msg = errorObj?.stringOrNull("message")
                    ?.let { maskAiSecrets(it, secrets).trim() }
                    ?.takeIf { it.isNotEmpty() }
                    ?: "Response failed"
                terminated = true
                out += AiStreamEvent.Failed(msg)
            }
            "error" -> failFromJson(json, out)
        }
    }

    private fun handleAnthropic(eventName: String?, json: AiJsonObject, out: MutableList<AiStreamEvent>) {
        val type = json.stringOrNull("type") ?: eventName.orEmpty()
        when (type) {
            "message_start" -> {
                json.objOrNull("message")?.objOrNull("usage")?.let { u ->
                    u.intOrNull("input_tokens")?.let { inputTokens = it }
                    u.intOrNull("output_tokens")?.let { outputTokens = it }
                }
            }
            "content_block_delta" -> {
                val delta = json.objOrNull("delta") ?: return
                when (delta.stringOrNull("type")) {
                    "text_delta" -> {
                        val text = delta.stringOrNull("text").orEmpty()
                        if (text.isNotEmpty()) out += AiStreamEvent.TextDelta(text)
                    }
                    "thinking_delta" -> {
                        val thinking = delta.stringOrNull("thinking").orEmpty()
                        if (thinking.isNotEmpty()) out += AiStreamEvent.ReasoningDelta(thinking)
                    }
                }
            }
            "message_delta" -> {
                json.objOrNull("delta")?.stringOrNull("stop_reason")?.takeIf { it.isNotEmpty() }?.let { reason ->
                    finishReason = reason
                    if (reason == "max_tokens") truncated = true
                }
                json.objOrNull("usage")?.let { u ->
                    u.intOrNull("input_tokens")?.let { inputTokens = it }
                    u.intOrNull("output_tokens")?.let { outputTokens = it }
                }
            }
            "message_stop" -> {
                terminated = true
                out += fragments.done(buildUsage())
            }
            "error" -> failFromJson(json, out)
        }
    }

    private fun handleGemini(json: AiJsonObject, out: MutableList<AiStreamEvent>) {
        if (json.has("error") && json.opt("error") != null) {
            failFromJson(json, out)
            return
        }
        val candidate = json.arrayOrNull("candidates")?.objOrNull(0)
        val parts = candidate?.objOrNull("content")?.arrayOrNull("parts")
        if (parts != null) {
            for (i in 0 until parts.size) {
                val part = parts.objOrNull(i) ?: continue
                val text = part.stringOrNull("text").orEmpty()
                if (text.isEmpty()) continue
                if (part.booleanOrNull("thought") == true) {
                    out += AiStreamEvent.ReasoningDelta(text)
                } else {
                    out += AiStreamEvent.TextDelta(text)
                }
            }
        }
        candidate?.stringOrNull("finishReason")?.takeIf { it.isNotEmpty() }?.let { reason ->
            finishReason = reason
            if (reason == "MAX_TOKENS") truncated = true
        }
        json.objOrNull("usageMetadata")?.let { u ->
            u.intOrNull("promptTokenCount")?.let { inputTokens = it }
            u.intOrNull("candidatesTokenCount")?.let { outputTokens = it }
            u.intOrNull("totalTokenCount")?.let { totalTokens = it }
        }
    }

    private fun failFromJson(json: AiJsonObject, out: MutableList<AiStreamEvent>) {
        val err = json.opt("error")
        val raw = when (err) {
            is AiJsonObject -> err.stringOrNull("message") ?: err.stringOrNull("type")
            is String -> err
            else -> null
        } ?: json.stringOrNull("message") ?: "Provider returned an error"
        val masked = maskAiSecrets(raw, secrets).replace(Regex("\\s+"), " ").trim()
        val bounded = if (masked.length <= ERROR_DETAIL_MAX) masked else masked.take(ERROR_DETAIL_MAX - 1) + "…"
        terminated = true
        out += AiStreamEvent.Failed(bounded)
    }

    private fun buildUsage(): AiUsage? {
        val total = totalTokens ?: if (inputTokens != null || outputTokens != null) {
            (inputTokens ?: 0) + (outputTokens ?: 0)
        } else null
        val usage = AiUsage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            totalTokens = total,
            truncated = truncated,
            finishReason = finishReason,
        )
        return if (usage.hasAny || finishReason != null) usage else null
    }
}

// --- NSURLSession streaming client ---

private object NoopCallHandle : AiCallHandle {
    override fun cancel() = Unit
}

class IosAiClient : AiStream {
    override fun stream(request: AiAsk, onEvent: (AiStreamEvent) -> Unit): AiCallHandle = with(request) {
        stream(provider, apiKey, model, systemPrompt, messages, thinkingEffort, maxTokens, tools, finishWithoutTools, onEvent)
    }

    fun stream(
        provider: AiProviderConfig,
        apiKey: String,
        model: String,
        systemPrompt: String,
        messages: List<AiRequestMessage>,
        thinkingEffort: String = "",
        maxTokens: Int = provider.maxTokens,
        tools: Set<AiTool> = emptySet(),
        finishWithoutTools: Boolean = false,
        onEvent: (AiStreamEvent) -> Unit,
    ): AiCallHandle {
        val prepared = try {
            buildRequest(
                provider = provider,
                apiKey = apiKey,
                model = model,
                systemPrompt = systemPrompt,
                messages = messages,
                thinkingEffort = thinkingEffort,
                maxTokens = maxTokens,
                tools = tools,
                finishWithoutTools = finishWithoutTools,
            )
        } catch (failure: Throwable) {
            onEvent(AiStreamEvent.Failed(failure.message ?: "Invalid request"))
            return NoopCallHandle
        }

        val nsUrl = NSURL.URLWithString(prepared.url)
        if (nsUrl == null) {
            onEvent(AiStreamEvent.Failed("Invalid request URL"))
            return NoopCallHandle
        }

        val request = NSMutableURLRequest.requestWithURL(nsUrl).apply {
            setHTTPMethod("POST")
            prepared.headers.forEach { (key, value) -> setValue(value, forHTTPHeaderField = key) }
            val bodyBytes = prepared.body.encodeToByteArray()
            val bodyData = bodyBytes.usePinned {
                NSData.create(bytes = if (bodyBytes.isEmpty()) null else it.addressOf(0), length = bodyBytes.size.convert())
            }
            setHTTPBody(bodyData)
        }

        val config = NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            timeoutIntervalForRequest = 60.0
            timeoutIntervalForResource = 300.0
            HTTPCookieStorage = null
            URLCredentialStorage = null
            URLCache = null
        }

        val secrets = listOf(apiKey.trim()).filter { it.isNotEmpty() }
        val delegate = StreamDelegate(provider.protocol, secrets, onEvent)
        val session = NSURLSession.sessionWithConfiguration(config, delegate, null)
        val task = session.dataTaskWithRequest(request)
        delegate.bind(session, task)
        task.resume()
        return object : AiCallHandle {
            override fun cancel() = delegate.cancel()
        }
    }

    fun fetchModels(
        provider: AiProviderConfig,
        apiKey: String,
        onResult: (Result<List<String>>) -> Unit,
    ): AiCallHandle {
        val prepared = try {
            buildModelsRequest(provider, apiKey)
        } catch (failure: Throwable) {
            onResult(Result.failure(failure))
            return NoopCallHandle
        }

        val nsUrl = NSURL.URLWithString(prepared.url)
        if (nsUrl == null) {
            onResult(Result.failure(IllegalArgumentException("Invalid request URL")))
            return NoopCallHandle
        }

        val request = NSMutableURLRequest.requestWithURL(nsUrl).apply {
            setHTTPMethod("GET")
            prepared.headers.forEach { (key, value) -> setValue(value, forHTTPHeaderField = key) }
        }

        val config = NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            timeoutIntervalForRequest = 30.0
            timeoutIntervalForResource = 30.0
            HTTPCookieStorage = null
            URLCredentialStorage = null
            URLCache = null
        }

        val secrets = listOf(apiKey.trim()).filter { it.isNotEmpty() }
        val delegate = JsonDelegate(secrets, MODELS_BODY_CAP) { result ->
            onResult(result.mapCatching { parseModelsResponse(provider.protocol, it) })
        }
        val session = NSURLSession.sessionWithConfiguration(config, delegate, null)
        val task = session.dataTaskWithRequest(request)
        delegate.bind(session, task)
        task.resume()
        return object : AiCallHandle {
            override fun cancel() = delegate.cancel()
        }
    }

    internal suspend fun postJson(url: String, key: String, body: String, post: JsonPost): String {
        require(key.isNotBlank() && key.none { it.isISOControl() })
        val request = NSMutableURLRequest.requestWithURL(requireNotNull(NSURL.URLWithString(url))).apply {
            setHTTPMethod("POST")
            setTimeoutInterval(post.timeoutSeconds)
            setValue("Bearer $key", forHTTPHeaderField = "Authorization")
            setValue("application/json", forHTTPHeaderField = "Content-Type")
            val bytes = body.encodeToByteArray()
            setHTTPBody(bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.convert()) })
        }
        val config = NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            timeoutIntervalForRequest = post.timeoutSeconds
            timeoutIntervalForResource = 300.0
            HTTPCookieStorage = null
            URLCredentialStorage = null
            URLCache = null
        }
        return suspendCancellableCoroutine { waiting ->
            val delegate = JsonDelegate(listOf(key), post.limit) { waiting.resumeWith(it) }
            val session = NSURLSession.sessionWithConfiguration(config, delegate, null)
            val task = session.dataTaskWithRequest(request)
            delegate.bind(session, task)
            waiting.invokeOnCancellation { delegate.cancel() }
            task.resume()
        }
    }

    fun testConnection(
        provider: AiProviderConfig,
        apiKey: String,
        model: String,
        onResult: (Boolean, String) -> Unit,
    ): AiCallHandle {
        val lock = CoreLock()
        var reported = false
        val preview = StringBuilder()

        fun report(ok: Boolean, detail: String) {
            val shouldEmit = lock.locked {
                if (reported) false else {
                    reported = true
                    true
                }
            }
            if (shouldEmit) onResult(ok, detail)
        }

        return stream(
            provider = provider,
            apiKey = apiKey,
            model = model,
            systemPrompt = "",
            messages = listOf(AiRequestMessage(role = "user", text = "Reply with OK.")),
            thinkingEffort = "",
            maxTokens = 16,
        ) { event ->
            when (event) {
                is AiStreamEvent.TextDelta -> lock.locked {
                    if (preview.length < 120) preview.append(event.delta)
                }
                is AiStreamEvent.ReasoningDelta -> Unit
                is AiStreamEvent.Done -> {
                    val reply = lock.locked { preview.toString().trim() }
                    report(true, reply.ifEmpty { "OK" })
                }
                is AiStreamEvent.Failed -> report(false, event.message)
            }
        }
    }
}

private class StreamDelegate(
    protocol: AiApiProtocol,
    private val secrets: List<String>,
    private val onEvent: (AiStreamEvent) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val lock = CoreLock()
    private val parser = AiSseParser(protocol, secrets)
    private val errorBytes = Buffer()
    private var session: NSURLSession? = null
    private var task: NSURLSessionDataTask? = null
    private var httpStatus: Int? = null
    private var cancelled = false
    private var finished = false

    fun bind(session: NSURLSession, task: NSURLSessionDataTask) = lock.locked {
        this.session = session
        this.task = task
    }

    fun cancel() {
        val toInvalidate = lock.locked {
            if (cancelled) return
            cancelled = true
            finished = true
            val s = session
            session = null
            task = null
            s
        }
        toInvalidate?.invalidateAndCancel()
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        completionHandler(null)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        val allow = lock.locked {
            if (cancelled || finished) return@locked false
            val http = didReceiveResponse as? NSHTTPURLResponse ?: return@locked false
            httpStatus = http.statusCode.toInt()
            true
        }
        completionHandler(if (allow) NSURLSessionResponseAllow else NSURLSessionResponseCancel)
    }

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        if (didReceiveData.length == 0uL) return
        val chunk = didReceiveData.bytes?.reinterpret<ByteVar>()?.readBytes(didReceiveData.length.toInt()) ?: return
        val events = lock.locked {
            if (cancelled || finished) return
            val status = httpStatus
            if (status != null && status in 200..299) {
                val parsed = parser.feed(chunk)
                if (parsed.any { it is AiStreamEvent.Done || it is AiStreamEvent.Failed }) {
                    finished = true
                }
                parsed
            } else {
                val remaining = ERROR_BODY_CAP - errorBytes.size
                if (remaining > 0L) {
                    errorBytes.write(chunk, 0, minOf(chunk.size, remaining.toInt()))
                }
                emptyList()
            }
        }
        dispatch(events)
        if (events.any { it is AiStreamEvent.Done || it is AiStreamEvent.Failed }) {
            invalidateSession()
        }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        val events = lock.locked {
            if (cancelled || finished) return@locked emptyList()
            finished = true
            when {
                didCompleteWithError != null -> {
                    val desc = maskAiSecrets(didCompleteWithError.localizedDescription, secrets)
                    listOf(AiStreamEvent.Failed(desc.ifBlank { "Network error" }, httpStatus))
                }
                httpStatus == null || httpStatus !in 200..299 -> {
                    val body = runCatching { errorBytes.readUtf8() }.getOrDefault("")
                    listOf(AiStreamEvent.Failed(parseHttpErrorMessage(httpStatus, body, secrets), httpStatus))
                }
                else -> parser.finish()
            }
        }
        invalidateSession()
        dispatch(events)
    }

    private fun dispatch(events: List<AiStreamEvent>) {
        for (event in events) {
            if (lock.locked { cancelled }) return
            onEvent(event)
        }
    }

    private fun invalidateSession() {
        val toInvalidate = lock.locked {
            val s = session
            session = null
            task = null
            s
        }
        toInvalidate?.invalidateAndCancel()
    }
}

internal fun readJsonReply(status: Int?, bytes: Buffer, failure: NSError?, secrets: List<String>): String {
    if (status != null && status !in 200..299) {
        throw AiRequestError(status, parseHttpErrorMessage(status, bytes.readUtf8(), secrets))
    }
    if (failure != null) {
        val timeout = failure.domain == NSURLErrorDomain && failure.code == NSURLErrorTimedOut.toLong()
        val detail = maskAiSecrets(failure.localizedDescription, secrets).ifBlank { "Network error" }
        throw AiRequestError(null, detail, if (timeout) AiRequestError.Reason.TIMEOUT else AiRequestError.Reason.REQUEST)
    }
    if (status == null) throw AiRequestError(null, "Missing HTTP response")
    return bytes.readUtf8()
}

private class JsonDelegate(
    private val secrets: List<String>,
    private val limit: Int,
    private val onResult: (Result<String>) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val lock = CoreLock()
    private val bodyBytes = Buffer()
    private var session: NSURLSession? = null
    private var task: NSURLSessionDataTask? = null
    private var httpStatus: Int? = null
    private var cancelled = false
    private var finished = false

    fun bind(session: NSURLSession, task: NSURLSessionDataTask) = lock.locked {
        this.session = session
        this.task = task
    }

    fun cancel() {
        val toInvalidate = lock.locked {
            if (cancelled) return
            cancelled = true
            finished = true
            val s = session
            session = null
            task = null
            s
        }
        toInvalidate?.invalidateAndCancel()
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        completionHandler(null)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        val allow = lock.locked {
            if (cancelled || finished) return@locked false
            val http = didReceiveResponse as? NSHTTPURLResponse ?: return@locked false
            httpStatus = http.statusCode.toInt()
            true
        }
        completionHandler(if (allow) NSURLSessionResponseAllow else NSURLSessionResponseCancel)
    }

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        if (didReceiveData.length == 0uL) return
        val chunk = didReceiveData.bytes?.reinterpret<ByteVar>()?.readBytes(didReceiveData.length.toInt()) ?: return
        var overflow = false
        lock.locked {
            if (cancelled || finished) return
            val status = httpStatus
            val cap = if (status != null && status in 200..299) limit.toLong() else ERROR_BODY_CAP.toLong()
            if (status != null && status in 200..299) {
                if (bodyBytes.size + chunk.size > cap) {
                    finished = true
                    overflow = true
                } else {
                    bodyBytes.write(chunk)
                }
            } else {
                val remaining = cap - bodyBytes.size
                if (remaining > 0L) {
                    bodyBytes.write(chunk, 0, minOf(chunk.size, remaining.toInt()))
                }
            }
        }
        if (overflow) {
            invalidateSession()
            onResult(Result.failure(AiRequestError(null, "Response too large", AiRequestError.Reason.RESPONSE_TOO_LARGE)))
        }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        val result: Result<String>? = lock.locked {
            if (cancelled || finished) return@locked null
            finished = true
            runCatching { readJsonReply(httpStatus, bodyBytes, didCompleteWithError, secrets) }
        }
        invalidateSession()
        if (result != null && !lock.locked { cancelled }) {
            onResult(result)
        }
    }

    private fun invalidateSession() {
        val toInvalidate = lock.locked {
            val s = session
            session = null
            task = null
            s
        }
        toInvalidate?.invalidateAndCancel()
    }
}
