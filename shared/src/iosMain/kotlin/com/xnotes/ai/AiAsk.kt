package com.xnotes.ai

import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AiAsk(
    val provider: AiProviderConfig,
    val apiKey: String,
    val model: String,
    val systemPrompt: String,
    val messages: List<AiRequestMessage>,
    val thinkingEffort: String = "",
    val maxTokens: Int = provider.maxTokens,
    val tools: Set<AiTool> = emptySet(),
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

class AiRequestError(val status: Int?, detail: String) : Exception(detail)

/** Cancellation owns only this HTTP task. The caller owns the whole multi-turn job. */
internal suspend fun AiStream.collectReply(request: AiAsk, delta: (AiStreamEvent) -> Unit = {}): AiReply =
    suspendCancellableCoroutine { waiting ->
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val call = stream(request) { event ->
            if (!waiting.isActive) return@stream
            when (event) {
                is AiStreamEvent.Done -> waiting.resume(AiReply(content.toString(), reasoning.toString(), event))
                is AiStreamEvent.Failed -> waiting.resumeWithException(AiRequestError(event.httpStatus, event.message))
                is AiStreamEvent.TextDelta, is AiStreamEvent.ReasoningDelta -> {
                    if (event is AiStreamEvent.TextDelta) content.append(event.delta)
                    if (event is AiStreamEvent.ReasoningDelta) reasoning.append(event.delta)
                    if (content.length + reasoning.length > 2_000_000) {
                        waiting.resumeWithException(AiRequestError(null, "Response too large"))
                    } else delta(event)
                }
            }
        }
        waiting.invokeOnCancellation { call.cancel() }
    }
