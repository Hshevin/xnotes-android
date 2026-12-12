package com.xnotes.ai

data class AiToolCall(val id: String, val name: String, val arguments: String)

enum class AiTool(val method: String, val description: String, vararg val parameters: String) {
    READ("pdf_read", "Read text from up to five 1-based PDF pages. end_page defaults to start_page.",
        "attachment_id", "start_page", "end_page?"),
    SEARCH("pdf_search", "Find text in up to 50 PDF pages (default from page 1). Returns excerpts with page numbers.",
        "attachment_id", "query", "start_page?", "end_page?"),
    VIEW("pdf_view_page", "View one 1-based PDF page as an image, for figures, formulas or scans. Four images per answer.",
        "attachment_id", "page"),
    WEB("web_search", "Search the web with up to five queries, each no longer than 128 characters.", "queries"),
    FETCH("web_fetch", "Fetch a specific HTTP(S) page as Markdown.", "url");

    val pdf get() = this == READ || this == SEARCH || this == VIEW
}

internal fun AiJsonBuilder.functions(methods: Set<AiTool>, finishWithoutTools: Boolean, responses: Boolean) {
    if (methods.isEmpty()) return
    if (finishWithoutTools) name("tool_choice").value("none")
    if (responses) name("include").beginArray().value("reasoning.encrypted_content").endArray()
    name("tools").beginArray()
    for (method in methods) {
        beginObject().name("type").value("function")
        if (!responses) name("function").beginObject()
        name("name").value(method.method).name("description").value(method.description)
        name("parameters").beginObject().name("type").value("object").name("properties").beginObject()
        for (param in method.parameters) {
            val field = param.removeSuffix("?")
            name(field).beginObject().name("type")
            when (field) {
                "page", "start_page", "end_page" -> value("integer").name("minimum").value(1)
                "queries" -> value("array").name("items").beginObject().name("type").value("string")
                    .endObject().name("minItems").value(1).name("maxItems").value(5)
                else -> value("string")
            }
            endObject()
        }
        endObject().name("required").beginArray()
        method.parameters.filterNot { it.endsWith('?') }.forEach { value(it) }
        endArray().endObject()
        if (!responses) endObject()
        endObject()
    }
    endArray()
}

internal fun AiJsonBuilder.chatCalls(message: AiRequestMessage) {
    message.callId?.let { name("tool_call_id").value(it) }
    if (message.calls.isEmpty()) return
    if (message.reasoning.isNotEmpty()) name("reasoning_content").value(message.reasoning)
    name("tool_calls").beginArray()
    for (call in message.calls) {
        beginObject().name("type").value("function").name("id").value(call.id)
            .name("function").beginObject().name("name").value(call.name)
            .name("arguments").value(call.arguments).endObject().endObject()
    }
    endArray()
}

internal fun AiJsonBuilder.responseCalls(message: AiRequestMessage): Boolean {
    message.callId?.let {
        beginObject().name("type").value("function_call_output").name("call_id").value(it)
            .name("output").value(message.text).endObject()
        return true
    }
    if (message.calls.isEmpty()) return false
    for (json in message.reasoningItems) {
        val item = parseAiJsonObject(json) ?: continue
        if (item.string("type") == "reasoning") writeAny(item)
    }
    if (message.text.isNotEmpty()) beginObject().name("role").value("assistant").name("content").value(message.text).endObject()
    for (call in message.calls) {
        beginObject().name("type").value("function_call").name("call_id").value(call.id)
            .name("name").value(call.name).name("arguments").value(call.arguments).endObject()
    }
    return true
}

/** An SSE stream may interleave argument fragments for several indexed calls. */
internal class ToolFragments {
    private class Partial {
        var id = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }
    private val partials = mutableMapOf<Int, Partial>()
    private val reasoning = mutableListOf<String>()
    private var remaining = 512 * 1024
    private var invalid = false

    fun chat(array: AiJsonArray) {
        for ((position, value) in array.elements.withIndex()) {
            val item = value as? AiJsonObject ?: continue
            val index = item.intOrNull("index") ?: position
            val function = item.objOrNull("function")
            append(index, item.string("id"), function?.string("name").orEmpty(), function?.string("arguments").orEmpty())
        }
    }

    fun output(item: AiJsonObject) {
        when (item.string("type")) {
            "function_call" -> append(partials.size, item.string("call_id"), item.string("name"), item.string("arguments"))
            "reasoning" -> {
                val json = AiJsonBuilder().writeAny(item).toString()
                remaining -= json.length
                if (remaining >= 0) reasoning += json else invalid = true
            }
        }
    }

    private fun append(index: Int, id: String, name: String, args: String) {
        remaining -= id.length + name.length + args.length
        if (index !in 0..63 || remaining < 0) { invalid = true; return }
        val partial = partials.getOrPut(index) { Partial() }
        if (id.isNotEmpty()) {
            if (partial.id.isNotEmpty() && partial.id != id) invalid = true
            partial.id = id
        }
        partial.name.append(name)
        partial.arguments.append(args)
    }

    fun done(usage: AiUsage?): AiStreamEvent {
        val calls = partials.keys.sorted().map { i ->
            val p = partials.getValue(i)
            AiToolCall(p.id.ifEmpty { "call_$i" }, p.name.toString(), p.arguments.toString())
        }
        if (invalid || calls.any { it.name.isBlank() } || calls.distinctBy { it.id }.size != calls.size)
            return AiStreamEvent.Failed("Invalid tool calls")
        return AiStreamEvent.Done(usage, calls, if (calls.isEmpty()) emptyList() else reasoning.toList())
    }
}
