package com.xnotes.ai

/** A picture an image model painted: its bytes and the file extension its format takes. */
class AiImage(val bytes: ByteArray, val extension: String)

object AiImageSpec {
    const val MAX_PROMPT = 4000
    /** Largest picture kept: a template package holds at most 16 MiB in all. */
    const val MAX_BYTES = 15 * 1024 * 1024
    /** Raw reply size read at most: the picture in base64 and its envelope. */
    const val MAX_RESPONSE = 24 * 1024 * 1024

    /** A portrait size the model takes: gpt-image's 2:3, DALL·E 3's 4:7; DALL·E 2 paints squares only. */
    fun size(model: String): String = when {
        model.startsWith("dall-e-2") -> "1024x1024"
        model.startsWith("dall-e") -> "1024x1792"
        else -> "1024x1536"
    }

    /** "png", "jpg" or "webp" from the file's signature; null for anything else. */
    fun extension(b: ByteArray): String? = when {
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "png"
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "jpg"
        b.size >= 12 && b.decodeToString(0, 4) == "RIFF" && b.decodeToString(8, 12) == "WEBP" -> "webp"
        else -> null
    }
}
