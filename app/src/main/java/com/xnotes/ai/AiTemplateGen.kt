package com.xnotes.ai

import com.xnotes.core.template.TemplateKind
import com.xnotes.ai.AiTemplateSpec.Generated
import com.xnotes.ai.AiTemplateSpec.MAX_REQUEST
import com.xnotes.ai.AiTemplateSpec.MIN_OUTPUT_TOKENS
import com.xnotes.ai.AiTemplateSpec.Stage
import com.xnotes.ai.AiTemplateSpec.instructions

object AiTemplateGen {
    /**
     * The routes a template is made through: the text model [text] (provider ID and model) picked on the
     * form, else [config]'s default; the image model's provider [imageProvider] and [imageModel] picked
     * there, each else the image model set in AI settings. A provider that no longer exists is never
     * swapped for another; an image route without a model name is none.
     */
    fun routes(config: AiConfig, text: Pair<String, String>?, imageProvider: String?, imageModel: String?): Pair<AiConfig, AiConfig?> {
        val writer = text?.takeIf { (p, m) -> config.providerOf(p) != null && m.isNotBlank() }?.let { (p, m) -> config.route(p, m.trim()) } ?: config
        val provider = imageProvider ?: config.imageProvider
        val model = (imageModel ?: config.imageModel).trim()
        val painter = if (config.providerOf(provider) != null && model.isNotEmpty()) config.route(provider, model) else null
        return writer to painter
    }

    /**
     * A checked template of [kind] for [request], from [config]'s default provider and model with
     * [guide] as the system prompt. With [painter] (an image model's route, covers only) the
     * template is built around one picture that model then paints from the description the text
     * model wrote. Throws [IllegalStateException] with a user-facing reason when no usable template
     * came back.
     */
    suspend fun generate(
        config: AiConfig, client: AiTransport, guide: String, request: String, kind: TemplateKind,
        painter: AiConfig? = null, stage: suspend (Stage) -> Unit = {},
    ): Generated {
        val ask = request.trim()
        require(ask.isNotEmpty()) { AiText.t(AiMsg.TEMPLATE_GEN_EMPTY) }
        require(ask.length <= MAX_REQUEST) { AiText.t(AiMsg.TEMPLATE_GEN_TOO_LONG, MAX_REQUEST) }
        require(config.url.isNotBlank() && config.key.isNotBlank() && config.model.isNotBlank()) { AiText.t(AiMsg.PROVIDER_NOT_CONFIGURED) }
        val picture = painter != null && kind == TemplateKind.COVER
        if (picture) require(painter!!.url.isNotBlank() && painter.key.isNotBlank() && painter.model.isNotBlank()) { AiText.t(AiMsg.IMAGE_MODEL_REQUIRED) }
        val settings = config.copy(instructions = instructions(guide, kind, picture), maxTokens = maxOf(config.maxTokens, MIN_OUTPUT_TOKENS))
        val paint: (suspend (String) -> AiImage)? = if (picture) ({ prompt -> client.image(painter!!, prompt) }) else null
        return try {
            AiTemplateSpec.generate(ask, kind, stage, paint) { turns, attempt ->
                val reply = StringBuilder()
                client.stream(settings, turns.map { AiMessage(it.role, it.text) }) {
                    reply.append(it)
                    stage(Stage.Writing(attempt, reply.length))
                }
                reply.toString()
            }
        } catch (e: AiTemplateSpec.Invalid) {
            throw IllegalStateException(AiText.t(AiMsg.TEMPLATE_GEN_FAILED, e.reason))
        }
    }
}
