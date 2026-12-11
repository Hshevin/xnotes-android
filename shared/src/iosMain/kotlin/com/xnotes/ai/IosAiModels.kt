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

data class AiProviderConfig(
    val id: String,
    val name: String,
    val protocol: AiApiProtocol,
    val baseUrl: String,
    val models: List<String>,
    val defaultModel: String,
    val thinkingFormat: String = "auto", // auto | openai | openrouter | deepseek | qwen
    val maxTokens: Int = 4096,
)

data class AiSettings(
    val providers: List<AiProviderConfig> = emptyList(),
    val activeProviderId: String? = null,
    val activeModel: String = "",
    val thinkingEffort: String = "", // "" (default), "off", "low", "medium", "high"
    val systemPrompt: String = "",
    val maxTokens: Int = 4096,
) {
    fun activeProvider(): AiProviderConfig? = providers.firstOrNull { it.id == activeProviderId } ?: providers.firstOrNull()
    fun resolvedModel(): String = activeModel.ifBlank { activeProvider()?.defaultModel.orEmpty() }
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

data class AiTurn(
    val id: String,
    val role: String, // "user" | "assistant"
    val text: String,
    val reasoning: String = "",
    val imageCount: Int = 0,
    val usage: AiUsage? = null,
    val error: String? = null,
    val createdAtMs: Long = 0L,
)

data class AiChatSession(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val turns: List<AiTurn> = emptyList(),
)

object AiProviderPresets {
    fun presets(): List<AiProviderConfig> = listOf(
        AiProviderConfig(
            id = "preset-openai",
            name = "OpenAI",
            protocol = AiApiProtocol.OPENAI_RESPONSES,
            baseUrl = "https://api.openai.com/v1",
            models = listOf("gpt-4.1", "gpt-4.1-mini", "o4-mini", "gpt-4o"),
            defaultModel = "gpt-4.1",
            thinkingFormat = "openai",
            maxTokens = 4096,
        ),
        AiProviderConfig(
            id = "preset-deepseek",
            name = "DeepSeek",
            protocol = AiApiProtocol.OPENAI_CHAT,
            baseUrl = "https://api.deepseek.com/v1",
            models = listOf("deepseek-chat", "deepseek-reasoner"),
            defaultModel = "deepseek-chat",
            thinkingFormat = "deepseek",
            maxTokens = 4096,
        ),
        AiProviderConfig(
            id = "preset-anthropic",
            name = "Anthropic Claude",
            protocol = AiApiProtocol.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            models = listOf("claude-sonnet-4-5", "claude-opus-4-1", "claude-haiku-4-5"),
            defaultModel = "claude-sonnet-4-5",
            thinkingFormat = "auto",
            maxTokens = 4096,
        ),
        AiProviderConfig(
            id = "preset-gemini",
            name = "Google Gemini",
            protocol = AiApiProtocol.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com",
            models = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
            defaultModel = "gemini-2.5-flash",
            thinkingFormat = "auto",
            maxTokens = 4096,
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
            thinkingFormat = "openrouter",
            maxTokens = 4096,
        ),
    )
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

internal fun parseAiJsonObject(text: String): AiJsonObject? =
    runCatching { parseAiJson(text) as? AiJsonObject }.getOrNull()

/** Compact RFC 8259 JSON builder that leaves '/' unescaped for clean URLs and data URIs. */
internal class AiJsonBuilder(private val sb: StringBuilder = StringBuilder()) {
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
        sb.append('}')
        depth--
        return this
    }

    fun beginArray(): AiJsonBuilder {
        element()
        sb.append('[')
        push()
        return this
    }

    fun endArray(): AiJsonBuilder {
        sb.append(']')
        depth--
        return this
    }

    fun name(key: String): AiJsonBuilder {
        if (first[depth - 1]) first[depth - 1] = false else sb.append(',')
        writeString(key)
        sb.append(':')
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
