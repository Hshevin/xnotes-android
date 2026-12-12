package com.xnotes.ai

import kotlinx.coroutines.*

data class AiAsk(
    val provider: AiProviderConfig,
    val apiKey: String,
    val model: String,
    val systemPrompt: String,
    val messages: List<AiRequestMessage>,
    val thinkingEffort: String = "",
    val maxTokens: Int = provider.maxTokens,
    val tools: Set<AiTool> = emptySet(),
    val finishWithoutTools: Boolean = false,
) {
    override fun toString() = "AiAsk(provider=${provider.id}, model=$model)"
}

fun interface AiStream {
    fun stream(request: AiAsk, onEvent: (AiStreamEvent) -> Unit): AiCallHandle
}

data class AiReply(
    val text: String,
    val reasoning: String,
    val terminal: AiStreamEvent.Done,
) {
    fun handback() = AiRequestMessage("assistant", text, calls = terminal.calls,
        reasoning = reasoning, reasoningItems = terminal.reasoningItems)
}

class AiRequestError(val status: Int?, detail: String, val reason: Reason = Reason.REQUEST) : Exception(detail) {
    enum class Reason { REQUEST, TIMEOUT, RESPONSE_TOO_LARGE }
}

/** Cancellation owns only this HTTP task. The caller owns the whole multi-turn job. */
internal suspend fun AiStream.collectReply(request: AiAsk, delta: (AiStreamEvent) -> Unit = {}): AiReply {
    // A transport may synchronously emit deltas before it returns the cancellation handle.
    val response = CompletableDeferred<AiReply>()
    val content = StringBuilder()
    val reasoning = StringBuilder()
    val call = stream(request) { event ->
        if (!response.isActive) return@stream
        when (event) {
            is AiStreamEvent.Done -> response.complete(AiReply(content.toString(), reasoning.toString(), event))
            is AiStreamEvent.Failed -> response.completeExceptionally(AiRequestError(event.httpStatus, event.message))
            is AiStreamEvent.TextDelta, is AiStreamEvent.ReasoningDelta -> {
                if (event is AiStreamEvent.TextDelta) content.append(event.delta)
                if (event is AiStreamEvent.ReasoningDelta) reasoning.append(event.delta)
                if (content.length + reasoning.length > 2_000_000) {
                    response.completeExceptionally(AiRequestError(null, "Response too large"))
                } else delta(event)
            }
        }
    }
    return try {
        response.await()
    } catch (e: Throwable) {
        response.cancel()
        call.cancel()
        throw e
    }
}
