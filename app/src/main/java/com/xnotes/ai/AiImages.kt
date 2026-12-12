package com.xnotes.ai

import com.xnotes.ai.AiImageSpec.MAX_BYTES
import com.xnotes.ai.AiImageSpec.MAX_PROMPT
import com.xnotes.ai.AiImageSpec.extension
import com.xnotes.ai.AiImageSpec.size
import org.json.JSONObject

/**
 * Pictures through an OpenAI-style Images API (`POST …/images/generations`), as OpenAI's gpt-image
 * and DALL·E models and compatible providers serve them. Only the base64 data in the reply is used;
 * a URL the provider hands back instead is never fetched.
 */
object AiImages {
    /** `…/images/generations` beside `…/chat/completions`, under the same validated base URL. */
    fun endpoint(url: String): String = AiProtocol.base(url) + "/images/generations"

    fun request(model: String, prompt: String): JSONObject {
        val text = prompt.trim()
        require(model.isNotBlank()) { AiText.t(AiMsg.IMAGE_MODEL_REQUIRED) }
        require(text.isNotEmpty()) { AiText.t(AiMsg.IMAGE_INVALID_REPLY) }
        return JSONObject().put("model", model).put("prompt", text.take(MAX_PROMPT)).put("n", 1).put("size", size(model))
            // DALL·E answers with a link unless asked for the data; gpt-image always sends data and refuses the field.
            .also { if (model.startsWith("dall-e")) it.put("response_format", "b64_json") }
    }

    /** The picture in an Images API reply; [IllegalStateException] when there is none usable. */
    fun decode(body: String): AiImage {
        val data = runCatching { JSONObject(body).getJSONArray("data").getJSONObject(0) }.getOrNull()
        val encoded = data?.opt("b64_json") as? String ?: throw IllegalStateException(AiText.t(AiMsg.IMAGE_INVALID_REPLY))
        val bytes = runCatching { java.util.Base64.getMimeDecoder().decode(encoded) }.getOrNull() ?: throw IllegalStateException(AiText.t(AiMsg.IMAGE_INVALID_REPLY))
        check(bytes.size <= MAX_BYTES) { AiText.t(AiMsg.IMAGE_TOO_LARGE) }
        val ext = extension(bytes) ?: throw IllegalStateException(AiText.t(AiMsg.IMAGE_INVALID_REPLY))
        return AiImage(bytes, ext)
    }
}
