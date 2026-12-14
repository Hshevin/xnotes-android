package com.xnotes.ai

import com.xnotes.format.JsonPull
import com.xnotes.format.JsonPullException

enum class AiApiProtocol(val id: String) {
    OPENAI_CHAT("openai_chat"),
    OPENAI_RESPONSES("openai_responses"),
    ANTHROPIC("anthropic"),
    GEMINI("gemini");

    companion object {
        fun fromId(id: String?): AiApiProtocol = entries.firstOrNull { it.id == id } ?: OPENAI_CHAT
    }
}

data class AiModelOverride(
    val tokenField: String = "",
    val thinkingLevels: Map<String, String>? = null,
)

data class AiProviderConfig(
    val id: String,
    val name: String,
    val protocol: AiApiProtocol,
    val baseUrl: String,
    val models: List<String>,
    val defaultModel: String,
    val thinkingFormat: String = "auto", // auto | openai | openrouter | deepseek | qwen
    val maxTokens: Int = 4096,
    val imageModels: List<String> = emptyList(),
    val thinkingLevels: Map<String, String>? = null,
    val modelOverrides: Map<String, AiModelOverride> = emptyMap(),
) {
    val label: String
        get() = name.trim().ifEmpty { extractHost(baseUrl).ifEmpty { protocol.id } }

    val modelChoices: List<String>
        get() {
            val cleaned = models.map(String::trim).filter(String::isNotEmpty).distinct()
            if (cleaned.isNotEmpty()) return cleaned
            val def = defaultModel.trim()
            return if (def.isNotEmpty()) listOf(def) else emptyList()
        }

    val imageChoices: List<String>
        get() = imageModels.map(String::trim).filter(String::isNotEmpty).distinct()

    fun levelsFor(model: String): Map<String, String>? =
        modelOverrides[model.trim()]?.thinkingLevels ?: thinkingLevels

    fun tokenFieldFor(model: String): String =
        modelOverrides[model.trim()]?.tokenField.orEmpty()

    fun availableEfforts(model: String): List<String> =
        listOf("") + (levelsFor(model)?.keys?.toList() ?: IosAiThinking.defaultLevelNames(thinkingFormat, baseUrl))
}

data class AiSettings(
    val providers: List<AiProviderConfig> = emptyList(),
    val activeProviderId: String? = null,
    val activeModel: String = "",
    val thinkingEffort: String = "", // "" (default), "off", "low", "medium", "high"
    val systemPrompt: String = "",
    val maxTokens: Int = 4096,
    val attachPdfByDefault: Boolean = false,
    val imageProviderId: String = "",
    val imageModel: String = "",
) {
    fun activeProvider(): AiProviderConfig? = providers.firstOrNull { it.id == activeProviderId } ?: providers.firstOrNull()
    fun resolvedModel(): String = activeModel.ifBlank { activeProvider()?.defaultModel.orEmpty() }
    fun providerOf(id: String?): AiProviderConfig? = if (id.isNullOrBlank()) null else providers.firstOrNull { it.id == id }

    fun availableEfforts(providerId: String? = activeProviderId, model: String = resolvedModel()): List<String> {
        val p = providerOf(providerId) ?: activeProvider()
        return p?.availableEfforts(model) ?: IosAiThinking.LEVELS
    }

    fun withValidDefault(): AiSettings {
        val imgProvider = providerOf(imageProviderId)
        val cleanImgModel = imageModel.trim()
        val (validImgProvider, validImgModel) = if (imgProvider != null && cleanImgModel.isNotEmpty() && cleanImgModel in imgProvider.imageChoices) {
            imgProvider.id to cleanImgModel
        } else {
            "" to ""
        }
        val p = providerOf(activeProviderId)?.takeIf { it.modelChoices.isNotEmpty() }
            ?: providers.firstOrNull { it.modelChoices.isNotEmpty() }
            ?: providerOf(activeProviderId)
            ?: providers.firstOrNull()
        if (p == null) {
            return copy(
                activeProviderId = null,
                activeModel = "",
                thinkingEffort = IosAiThinking.normalizeEffort(thinkingEffort.trim(), IosAiThinking.LEVELS),
                imageProviderId = validImgProvider,
                imageModel = validImgModel,
            )
        }
        val choices = p.modelChoices
        val trimmedModel = activeModel.trim()
        val trimmedDefault = p.defaultModel.trim()
        val validModel = when {
            trimmedModel.isNotEmpty() && trimmedModel in choices -> trimmedModel
            trimmedDefault.isNotEmpty() && trimmedDefault in choices -> trimmedDefault
            choices.isNotEmpty() -> choices.first()
            else -> trimmedDefault
        }
        val validEffort = IosAiThinking.normalizeEffort(thinkingEffort.trim(), p.availableEfforts(validModel))
        return copy(
            activeProviderId = p.id,
            activeModel = validModel,
            thinkingEffort = validEffort,
            imageProviderId = validImgProvider,
            imageModel = validImgModel,
        )
    }
}

data class AiUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
    val truncated: Boolean = false,
    val finishReason: String? = null,
) {
    val hasAny: Boolean get() = inputTokens != null || outputTokens != null || totalTokens != null || truncated
}

data class AiAttachment(
    val mimeType: String = "image/png",
    val base64Data: String,
    val label: String = "",
)

data class AiDraft(
    val text: String = "",
    val attachments: List<AiAttachment> = emptyList(),
    val pdf: AiPdf? = null,
    val search: Boolean = false,
)

enum class AiNotice { SEARCH_UNAVAILABLE, SEARCH_FAILED, TEXT_ONLY, DEFAULT_THINKING, PDF_LIMIT }
enum class AiStage { ANSWER, PDF_READ, PDF_SEARCH, PDF_VIEW, WEB_SEARCH, WEB_FETCH }

data class AiTurn(
    val id: String,
    val role: String, // "user" | "assistant"
    val text: String,
    val reasoning: String = "",
    val imageCount: Int = 0,
    val usage: AiUsage? = null,
    val error: String? = null,
    val createdAtMs: Long = 0L,
    val pdf: AiPdf? = null,
    val notices: Set<AiNotice> = emptySet(),
    val sources: List<String> = emptyList(),
)

data class AiChatSession(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val turns: List<AiTurn> = emptyList(),
    val providerId: String = "",
    val endpoint: String = "",
    val model: String = "",
    val thinkingEffort: String = "",
    val trashedAt: Long = 0L,
    val generating: Boolean = false,
    val draft: AiDraft = AiDraft(),
    /** The document the chat was started in, by its permanent identity; empty for one started at Home. */
    val sourceId: String = "",
    val sourceName: String = "",
)

object IosAiDefaults {
    const val INSTRUCTIONS_ZH = """你是笔记应用里的学习助手。用户会发来笔记、PDF 或画布的截图，并就其中内容提问。
- 先认清截图中实际可见的内容再回答；看不清、被截断或信息不足时直接说明，不要猜测或编造。
- 先给结论，再给必要的步骤或理由；保持简洁、有条理，可使用 Markdown 标题、列表和表格。
- 公式用清晰的纯文本书写（如 x^2 + y^2 = r^2），较长的推导放进代码块；不要使用 LaTeX。
- 讲解题目时说明关键思路和易错点；涉及事实、数据或引用时说明依据，不确定时明确指出。
- 使用与用户提问相同的语言回答。"""

    const val INSTRUCTIONS_EN = """You are a study assistant inside a note-taking app. The user sends screenshots of notes, PDFs or a canvas and asks about them.
- Read what is actually visible in the screenshot before answering. If it is unclear, cut off or missing information, say so; do not guess or invent.
- Lead with the answer, then the steps or reasons that matter. Keep it concise and structured; Markdown headings, lists and tables are fine.
- Write formulas as clear plain text (for example x^2 + y^2 = r^2) and put longer derivations in a code block; do not use LaTeX.
- When explaining a problem, give the key idea and common pitfalls. For facts, figures or quotations, state the basis, and say plainly when you are unsure.
- Answer in the language of the user's question."""

    const val MIN_MAX_TOKENS = 256
    const val MAX_MAX_TOKENS = 131072
    const val DEFAULT_MAX_TOKENS = 4096
    const val MAX_INSTRUCTIONS = 8000
    const val MAX_PROVIDERS = 20
    const val MAX_MODELS = 100

    fun instructions(language: String): String =
        if (language.lowercase().startsWith("zh")) INSTRUCTIONS_ZH else INSTRUCTIONS_EN
}

object IosAiModelKinds {
    enum class Kind { CHAT, IMAGE, OTHER }

    private val IMAGE = listOf(
        "gpt-image",
        "dall-e",
        "image",
        "imagen",
        "flux",
        "stable-diffusion",
        "sdxl",
        "sd3",
        "kolors",
        "cogview",
        "midjourney",
        "seedream",
    )
    private val OTHER = listOf(
        "embedding",
        "whisper",
        "tts",
        "transcribe",
        "moderation",
        "rerank",
        "audio",
        "realtime",
        "speech",
        "babbage",
        "davinci",
    )

    fun kind(model: String): Kind {
        val name = model.trim().lowercase()
        return when {
            IMAGE.any { it in name } -> Kind.IMAGE
            OTHER.any { it in name } -> Kind.OTHER
            else -> Kind.CHAT
        }
    }
}

object IosAiThinking {
    const val AUTO = "auto"
    const val OPENAI = "openai"
    const val OPENROUTER = "openrouter"
    const val DEEPSEEK = "deepseek"
    const val QWEN = "qwen"
    val FORMATS = listOf(AUTO, OPENAI, OPENROUTER, DEEPSEEK, QWEN)
    const val OFF = "off"
    const val ON = "on"
    val GRADED_LEVELS = listOf(OFF, "minimal", "low", "medium", "high", "xhigh")
    val TOGGLE_LEVELS = listOf(OFF, ON)
    val LEVELS = listOf("") + GRADED_LEVELS
    const val MAX_CUSTOM_LEVELS = 20
    val RESERVED_REQUEST_KEYS = setOf("model", "messages", "stream", "tools", "tool_choice")

    fun isValidLevelName(level: String): Boolean = level.isEmpty() ||
        (level.isNotBlank() && level.length <= 40 && level.none { it.isISOControl() || it == '\u2028' || it == '\u2029' })

    fun resolve(format: String, baseUrl: String): String {
        val lower = format.trim().lowercase()
        if (lower != AUTO && lower in FORMATS) return lower
        val host = extractHost(baseUrl)
        return when {
            host == "deepseek.com" || host.endsWith(".deepseek.com") -> DEEPSEEK
            host == "openrouter.ai" || host.endsWith(".openrouter.ai") -> OPENROUTER
            host.contains("dashscope") -> QWEN
            else -> OPENAI
        }
    }

    fun isToggleOnly(format: String, baseUrl: String): Boolean = when (resolve(format, baseUrl)) {
        DEEPSEEK, QWEN -> true
        else -> false
    }

    fun defaultLevelNames(format: String, baseUrl: String): List<String> =
        if (isToggleOnly(format, baseUrl)) TOGGLE_LEVELS else GRADED_LEVELS

    fun defaultLevels(format: String, baseUrl: String): LinkedHashMap<String, String> {
        val resolved = resolve(format, baseUrl)
        return defaultLevelNames(resolved, baseUrl).associateWithTo(linkedMapOf()) { level ->
            val on = level != OFF
            val out = AiJsonBuilder().beginObject()
            when (resolved) {
                DEEPSEEK -> out.name("thinking").beginObject()
                    .name("type").value(if (on) "enabled" else "disabled")
                    .endObject()
                QWEN -> out.name("enable_thinking").value(on)
                OPENROUTER -> {
                    out.name("reasoning").beginObject()
                    if (on) out.name("effort").value(level) else out.name("enabled").value(false)
                    out.endObject()
                }
                else -> out.name("reasoning_effort").value(if (on) level else "none")
            }
            out.endObject().toString()
        }
    }

    fun normalizeEffort(effort: String, available: List<String>): String {
        val trimmed = effort.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed in available) return trimmed
        val lower = trimmed.lowercase()
        available.firstOrNull { it.equals(lower, ignoreCase = true) }?.let { return it }
        if (ON in available && lower in GRADED_LEVELS && lower != OFF) return ON
        return ""
    }

    internal fun validatePayload(level: String, payloadJson: String): AiJsonObject {
        val parsed = try {
            parseAiJsonStrict(payloadJson)
        } catch (e: JsonPullException) {
            throw IllegalArgumentException("Invalid thinking payload for '$level': ${e.message ?: "invalid JSON"}")
        }
        val obj = parsed as? AiJsonObject
            ?: throw IllegalArgumentException("Invalid thinking payload for '$level': expected JSON object")
        val reserved = RESERVED_REQUEST_KEYS.firstOrNull { obj.has(it) }
        require(reserved == null) {
            "Invalid thinking payload for '$level': reserved key '$reserved' is not allowed"
        }
        return obj
    }

    fun normalizePayloadString(level: String, payloadJson: String): String {
        val obj = validatePayload(level, payloadJson)
        return AiJsonBuilder().writeAny(obj).toString()
    }
}

object AiProviderPresets {
    fun presets(): List<AiProviderConfig> = listOf(
        AiProviderConfig(
            id = "preset-deepseek",
            name = "DeepSeek",
            protocol = AiApiProtocol.OPENAI_CHAT,
            baseUrl = "https://api.deepseek.com/v1",
            models = listOf("deepseek-chat", "deepseek-reasoner"),
            defaultModel = "deepseek-chat",
            thinkingFormat = IosAiThinking.DEEPSEEK,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-openai",
            name = "OpenAI",
            protocol = AiApiProtocol.OPENAI_RESPONSES,
            baseUrl = "https://api.openai.com/v1",
            models = listOf("gpt-4.1", "gpt-4.1-mini", "o4-mini", "gpt-4o"),
            defaultModel = "gpt-4.1",
            thinkingFormat = IosAiThinking.OPENAI,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-openrouter",
            name = "OpenRouter",
            protocol = AiApiProtocol.OPENAI_CHAT,
            baseUrl = "https://openrouter.ai/api/v1",
            models = listOf(
                "openai/gpt-4.1",
                "anthropic/claude-sonnet-4.5",
                "google/gemini-2.5-pro",
                "deepseek/deepseek-r1",
            ),
            defaultModel = "openai/gpt-4.1",
            thinkingFormat = IosAiThinking.OPENROUTER,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-anthropic",
            name = "Anthropic Claude",
            protocol = AiApiProtocol.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            models = listOf("claude-sonnet-4-5", "claude-opus-4-1", "claude-haiku-4-5"),
            defaultModel = "claude-sonnet-4-5",
            thinkingFormat = IosAiThinking.AUTO,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-gemini",
            name = "Google Gemini",
            protocol = AiApiProtocol.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com",
            models = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
            defaultModel = "gemini-2.5-flash",
            thinkingFormat = IosAiThinking.AUTO,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-qwen",
            name = "Qwen / DashScope",
            protocol = AiApiProtocol.OPENAI_CHAT,
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            models = listOf("qwen-plus", "qwen-max", "qwen3-235b-a22b"),
            defaultModel = "qwen-plus",
            thinkingFormat = IosAiThinking.QWEN,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-moonshot",
            name = "Moonshot",
            protocol = AiApiProtocol.OPENAI_CHAT,
            baseUrl = "https://api.moonshot.cn/v1",
            models = listOf("kimi-k2-0711-preview", "moonshot-v1-8k"),
            defaultModel = "kimi-k2-0711-preview",
            thinkingFormat = IosAiThinking.AUTO,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-zhipu",
            name = "Zhipu",
            protocol = AiApiProtocol.OPENAI_CHAT,
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            models = listOf("glm-4.5", "glm-4-plus"),
            defaultModel = "glm-4.5",
            thinkingFormat = IosAiThinking.AUTO,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
        AiProviderConfig(
            id = "preset-siliconflow",
            name = "SiliconFlow",
            protocol = AiApiProtocol.OPENAI_CHAT,
            baseUrl = "https://api.siliconflow.cn/v1",
            models = listOf("deepseek-ai/DeepSeek-V3", "deepseek-ai/DeepSeek-R1"),
            defaultModel = "deepseek-ai/DeepSeek-V3",
            thinkingFormat = IosAiThinking.AUTO,
            maxTokens = IosAiDefaults.DEFAULT_MAX_TOKENS,
        ),
    )
}

internal fun extractHost(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return ""
    val sep = trimmed.indexOf("://")
    if (sep <= 0) return ""
    val rest = trimmed.substring(sep + 3)
    val slashIdx = rest.indexOf('/')
    val authority = (if (slashIdx < 0) rest else rest.substring(0, slashIdx))
        .substringBefore('?')
        .substringBefore('#')
        .substringAfterLast('@')
    if (authority.isEmpty()) return ""
    return if (authority.startsWith('[')) {
        val close = authority.indexOf(']')
        if (close > 1) authority.substring(0, close + 1).lowercase() else ""
    } else {
        authority.substringBefore(':').lowercase()
    }
}

// --- Lightweight internal JSON DOM & writer built on com.xnotes.format.JsonPull (zero extra deps) ---

internal class AiJsonObject(val fields: Map<String, Any?>) {
    fun opt(name: String): Any? = fields[name]
    fun has(name: String): Boolean = fields.containsKey(name)
    fun stringOrNull(name: String): String? = fields[name] as? String
    fun string(name: String, default: String = ""): String = fields[name] as? String ?: default
    fun intOrNull(name: String): Int? = when (val v = fields[name]) {
        is Long -> if (v in Int.MIN_VALUE..Int.MAX_VALUE) v.toInt() else null
        is Double -> if (v.isFinite() && v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) v.toInt() else null
        else -> null
    }
    fun longOrNull(name: String): Long? = when (val v = fields[name]) {
        is Long -> v
        is Double -> if (v.isFinite()) v.toLong() else null
        else -> null
    }
    fun booleanOrNull(name: String): Boolean? = fields[name] as? Boolean
    fun objOrNull(name: String): AiJsonObject? = fields[name] as? AiJsonObject
    fun arrayOrNull(name: String): AiJsonArray? = fields[name] as? AiJsonArray
}

internal class AiJsonArray(val elements: List<Any?>) {
    val size: Int get() = elements.size
    fun opt(index: Int): Any? = elements.getOrNull(index)
    fun objOrNull(index: Int): AiJsonObject? = elements.getOrNull(index) as? AiJsonObject
    fun stringOrNull(index: Int): String? = elements.getOrNull(index) as? String
}

private fun JsonPull.readAiValue(): Any? = when (peek()) {
    JsonPull.Token.BEGIN_OBJECT -> {
        beginObject()
        val fields = linkedMapOf<String, Any?>()
        while (hasNext()) {
            val name = nextName()
            fields[name] = readAiValue()
        }
        endObject()
        AiJsonObject(fields)
    }
    JsonPull.Token.BEGIN_ARRAY -> {
        beginArray()
        AiJsonArray(buildList { while (hasNext()) add(readAiValue()) }).also { endArray() }
    }
    JsonPull.Token.STRING -> nextString()
    JsonPull.Token.BOOLEAN -> nextBoolean()
    JsonPull.Token.NUMBER -> nextNumberLiteral().let { it.toLongOrNull() ?: it.toDoubleOrNull() ?: throw JsonPullException("Bad number") }
    JsonPull.Token.NULL -> {
        nextNull()
        null
    }
    else -> throw JsonPullException("Expected JSON value")
}

internal fun parseAiJson(text: String): Any? {
    val parser = JsonPull(text, strict = false)
    val value = parser.readAiValue()
    if (parser.peek() != JsonPull.Token.END_DOCUMENT) throw JsonPullException("Trailing JSON content")
    return value
}

internal fun parseAiJsonStrict(text: String, tokenLimit: Int = 1_048_576): Any? {
    val parser = JsonPull(text, strict = true, tokenLimit = tokenLimit)
    val value = parser.readAiValue()
    if (parser.peek() != JsonPull.Token.END_DOCUMENT) throw JsonPullException("Trailing JSON content")
    return value
}

internal fun parseAiJsonObject(text: String): AiJsonObject? =
    runCatching { parseAiJson(text) as? AiJsonObject }.getOrNull()

/** Compact or pretty-printed RFC 8259 JSON builder that leaves '/' unescaped for clean URLs and data URIs. */
internal class AiJsonBuilder(
    private val sb: StringBuilder = StringBuilder(),
    private val indent: Int = 0,
) {
    private var first = BooleanArray(32)
    private var depth = 0
    private var afterName = false

    fun beginObject(): AiJsonBuilder {
        element()
        sb.append('{')
        push()
        return this
    }

    fun endObject(): AiJsonBuilder {
        depth--
        if (indent > 0 && !first[depth]) {
            appendIndent()
        }
        sb.append('}')
        return this
    }

    fun beginArray(): AiJsonBuilder {
        element()
        sb.append('[')
        push()
        return this
    }

    fun endArray(): AiJsonBuilder {
        depth--
        if (indent > 0 && !first[depth]) {
            appendIndent()
        }
        sb.append(']')
        return this
    }

    fun name(key: String): AiJsonBuilder {
        if (first[depth - 1]) first[depth - 1] = false else sb.append(',')
        if (indent > 0) appendIndent()
        writeString(key)
        sb.append(if (indent > 0) ": " else ":")
        afterName = true
        return this
    }

    fun value(v: String): AiJsonBuilder {
        element()
        writeString(v)
        return this
    }

    fun value(v: Int): AiJsonBuilder {
        element()
        sb.append(v)
        return this
    }

    fun value(v: Long): AiJsonBuilder {
        element()
        sb.append(v)
        return this
    }

    fun value(v: Double): AiJsonBuilder {
        require(v.isFinite()) { "Non-finite JSON number" }
        element()
        sb.append(v)
        return this
    }

    fun value(v: Boolean): AiJsonBuilder {
        element()
        sb.append(if (v) "true" else "false")
        return this
    }

    fun nullValue(): AiJsonBuilder {
        element()
        sb.append("null")
        return this
    }

    fun writeAny(value: Any?): AiJsonBuilder = when (value) {
        null -> nullValue()
        is AiJsonObject -> {
            beginObject()
            for ((k, v) in value.fields) {
                name(k).writeAny(v)
            }
            endObject()
        }
        is AiJsonArray -> {
            beginArray()
            for (item in value.elements) {
                writeAny(item)
            }
            endArray()
        }
        is String -> value(value)
        is Int -> value(value)
        is Long -> value(value)
        is Double -> value(value)
        is Float -> value(value.toDouble())
        is Boolean -> value(value)
        else -> throw IllegalArgumentException("Unsupported JSON value: ${value::class.simpleName}")
    }

    override fun toString(): String = sb.toString()

    private fun push() {
        if (depth == first.size) first = first.copyOf(depth * 2)
        first[depth] = true
        depth++
    }

    private fun element() {
        if (afterName) {
            afterName = false
            return
        }
        if (depth == 0) return
        if (first[depth - 1]) first[depth - 1] = false else sb.append(',')
        if (indent > 0) appendIndent()
    }

    private fun appendIndent() {
        sb.append('\n')
        repeat(indent * depth) { sb.append(' ') }
    }

    private fun writeString(s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append("\\u")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }
}
