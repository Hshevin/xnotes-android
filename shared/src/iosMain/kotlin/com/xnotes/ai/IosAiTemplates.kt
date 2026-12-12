package com.xnotes.ai

import com.xnotes.core.template.TemplateKind
import com.xnotes.kio.KFiles
import kotlinx.coroutines.ensureActive
import okio.ByteString.Companion.decodeBase64
import okio.Path.Companion.toPath
import platform.Foundation.NSBundle
import kotlin.coroutines.coroutineContext

/** A single explicit form selection. Neither role falls back to a different provider. */
class AiTemplateRoute(val provider: AiProviderConfig, val model: String, internal val key: String) {
    init {
        require(key.isNotBlank() && key.none { it.isISOControl() })
        validateBaseUrl(provider.baseUrl)
    }
}

fun templateGuide(): String {
    val path = checkNotNull(NSBundle.mainBundle.pathForResource("templates", ofType = null)).toPath() / "AI.md"
    return KFiles.system.read(path) { readUtf8() }.also { check(it.isNotBlank()) }
}

class InvalidCoverImage : Exception()

class IosAiTemplates internal constructor(
    private val chat: AiStream,
    private val postImage: suspend (url: String, key: String, body: String, post: JsonPost) -> String,
) {
    constructor(client: IosAiClient = IosAiClient()) : this(client, client::postJson)

    suspend fun generate(
        request: String,
        kind: TemplateKind,
        writer: AiTemplateRoute,
        painter: AiTemplateRoute?,
        effort: String,
        onCoverChecked: (AiTemplateSpec.CheckedCover) -> Unit = {},
        stage: (AiTemplateSpec.Stage) -> Unit,
    ): AiTemplateSpec.Generated {
        require(writer.model in writer.provider.modelChoices)
        val image = painter?.takeIf { kind == TemplateKind.COVER }
        if (image != null) require(image.model in image.provider.imageChoices)
        val instructions = AiTemplateSpec.instructions(templateGuide(), kind, image != null)
        val paint: (suspend (String) -> AiImage)? = image?.let { route -> { prompt -> picture(route, prompt) } }
        return AiTemplateSpec.generate(request, kind, stage = {
            coroutineContext.ensureActive()
            stage(it)
        }, paint = paint, onCoverChecked = onCoverChecked) { turns, attempt ->
            coroutineContext.ensureActive()
            val ask = AiAsk(writer.provider, writer.key, writer.model, instructions,
                turns.map { AiRequestMessage(it.role, it.text) },
                IosAiThinking.normalizeEffort(effort, writer.provider.availableEfforts(writer.model)),
                maxOf(AiTemplateSpec.MIN_OUTPUT_TOKENS, writer.provider.maxTokens))
            var chars = 0
            chat.answerWithEffort(ask, mutableSetOf()) { event ->
                if (event is AiStreamEvent.TextDelta) {
                    chars += event.delta.length
                    stage(AiTemplateSpec.Stage.Writing(attempt, chars))
                }
            }.text
        }
    }

    suspend fun retryCover(cover: AiTemplateSpec.CheckedCover, painter: AiTemplateRoute): AiTemplateSpec.Generated {
        require(painter.model in painter.provider.imageChoices)
        return cover.withImage(picture(painter, cover.description))
    }

    private suspend fun picture(route: AiTemplateRoute, prompt: String): AiImage {
        coroutineContext.ensureActive()
        val base = validateBaseUrl(route.provider.baseUrl).normalizedBase
        val url = base.removeSuffix("/chat/completions").removeSuffix("/responses")
            .removeSuffix("/images/generations") + "/images/generations"
        val model = route.model
        val body = AiJsonBuilder().beginObject().name("model").value(model)
            .name("prompt").value(prompt.prefixCodePoints(AiImageSpec.MAX_PROMPT))
            .name("n").value(1).name("size").value(AiImageSpec.size(model))
        if (model.startsWith("dall-e")) body.name("response_format").value("b64_json")
        val raw = postImage(url, route.key, body.endObject().toString(), JsonPost.COVER_IMAGE)
        coroutineContext.ensureActive()
        return decodePicture(raw)
    }

    internal fun decodePicture(raw: String): AiImage {
        if (raw.length > AiImageSpec.MAX_RESPONSE) throw InvalidCoverImage()
        val data = try {
            (parseAiJsonStrict(raw, AiImageSpec.MAX_RESPONSE) as? AiJsonObject)
                ?.arrayOrNull("data")?.objOrNull(0)?.stringOrNull("b64_json")
        } catch (_: com.xnotes.format.JsonPullException) { null }
        val bytes = data?.decodeBase64()?.takeIf { it.size <= AiImageSpec.MAX_BYTES }?.toByteArray()
            ?: throw InvalidCoverImage()
        return AiImage(bytes, AiImageSpec.extension(bytes) ?: throw InvalidCoverImage())
    }
}
