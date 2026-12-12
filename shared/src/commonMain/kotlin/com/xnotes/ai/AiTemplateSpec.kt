package com.xnotes.ai

import com.xnotes.core.template.TNode
import com.xnotes.core.template.TemplateKind
import com.xnotes.format.TemplateFormatException
import com.xnotes.format.TemplateReader
import com.xnotes.format.JsonPull

/**
 * Android and iPad use the same bundled template guide and validate every proposed node with
 * the document reader. The text model may revise an invalid reply before an optional cover
 * image is requested. The form's prompt is independent of chat history and chat instructions.
 */
object AiTemplateSpec {
    const val MAX_ATTEMPTS = 3
    /** Output room for a template and a reasoning model's thinking, whatever the chat's own limit. */
    const val MIN_OUTPUT_TOKENS = 16000
    const val MAX_REQUEST = 2000

    /** Where the one picture of a cover painted here sits in its package; its extension follows the image's format. */
    const val PICTURE_SRC = "images/cover.png"

    /** Overrides the guide's "What to hand back", which assumes a chat assistant that makes files. */
    private fun inApp(kind: TemplateKind, picture: Boolean) = if (picture) """

## In-app generation (this replaces "What to hand back")

You are being called by the xnotes app itself, through its API. You cannot run code or create files;
the app reads your reply directly, has an image model paint the picture you describe, and packages
the two.

- Make a cover template, with `"kind": "cover"`, built around one picture: fill the page with a
  `rect` in the cover's colour, then exactly one `image` node with `"src": "$PICTURE_SRC"`,
  `"fit": "cover"` and a `position` that keeps the subject in view on a wide page, then any frame and
  a label to write the title on. No other `image` node.
- Reply with exactly two code blocks: the complete template JSON in one ```json block, then the
  picture's description for the image model in one ```prompt block.
- The description is in English, at most 800 characters: a portrait picture about 2:3, the subject,
  style, colours and light, with calm space where the label goes, and no text, letters or frame in
  the picture itself.
- Outside the blocks write at most one short sentence saying what you chose, in the language of the
  request. Write the `name`, `description`, labels and text on the page in the language of the request.
""" else """

## In-app generation (this replaces "What to hand back")

You are being called by the xnotes app itself, through its API. You cannot run code, create files or
make pictures, and the app reads your reply directly.

- Make a ${if (kind == TemplateKind.COVER) "cover template, with `\"kind\": \"cover\"`" else "page template"}.
- Reply with the complete template JSON in exactly one ```json code block. Outside the block write at
  most one short sentence saying what you chose, in the language of the request.
- Draw it with shapes and text only: no `image` nodes and no package.
- Write the `name`, `description`, parameter labels and any text on the page in the language of the
  request.
"""

    /** The system prompt: [guide] and the in-app note. */
    fun instructions(guide: String, kind: TemplateKind, picture: Boolean = false): String = guide.trimEnd() + "\n" + inApp(kind, picture)

    /** The picture description in [reply]'s last ```prompt block, or null. */
    fun extractPrompt(reply: String): String? =
        Regex("```prompt[ \\t]*\\r?\\n(.*?)```", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).findAll(reply).lastOrNull()
            ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** The template in [reply]: its last ```json block, else its last fenced block, else its outermost braces. */
    fun extract(reply: String): String? {
        val blocks = Regex("```([A-Za-z]*)[ \\t]*\\r?\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(reply).toList()
        blocks.lastOrNull { it.groupValues[1].equals("json", ignoreCase = true) }?.let { return it.groupValues[2].trim() }
        blocks.lastOrNull { it.groupValues[2].trimStart().startsWith("{") }?.let { return it.groupValues[2].trim() }
        val start = reply.indexOf('{')
        val end = reply.lastIndexOf('}')
        return if (start in 0 until end) reply.substring(start, end + 1) else null
    }

    /**
     * [text] when it is a usable template of [kind]; otherwise an [IllegalArgumentException] whose
     * message tells the model what to fix. The reader drops what it cannot use without a word, so
     * the nodes it kept are counted against those written.
     */
    fun check(text: String, kind: TemplateKind, picture: Boolean = false): String {
        require(text.length <= TemplateReader.MAX_BYTES && text.encodeToByteArray().size <= TemplateReader.MAX_BYTES) {
            "The template exceeds 1 MiB."
        }
        val written = mutableListOf<Map<*, *>>()
        val template = try {
            TemplateReader.readChecked(text) { collect(it, written) }
        } catch (e: TemplateFormatException) {
            throw IllegalArgumentException("It is not a valid xtemplate: ${e.message}.")
        }
        val images = written.filter { it["type"] == "image" }
        if (picture) require(images.size == 1 && images[0]["src"] == PICTURE_SRC) {
            "It must have exactly one `image` node, with `\"src\": \"$PICTURE_SRC\"`, for the picture the app paints."
        } else require(images.isEmpty()) {
            "It uses an `image` node, but a template made here cannot carry a picture. Draw it with shapes and text only."
        }
        require(template.kind == kind) {
            if (kind == TemplateKind.COVER) "It must be a cover template: set `\"kind\": \"cover\"` at the top level."
            else "It must be a page template: leave out `\"kind\": \"cover\"`."
        }
        val kept = count(template.root.children)
        require(kept > 0 && written.any { it["type"] != "group" && it["type"] != "repeat" }) { "It draws nothing: `items` holds no node the format defines." }
        require(kept >= written.size) {
            "${written.size - kept} of its ${written.size} nodes cannot be used and would be dropped. Use only the node types, " +
                "properties, units, functions and names the specification defines, and check every expression."
        }
        return text
    }

    private fun collect(nodes: List<*>, into: MutableList<Map<*, *>>) {
        for (node in nodes) {
            require(node is Map<*, *>) { "Each node must be an object." }
            into += node
            val children = node["children"] ?: continue
            require(children is List<*>) { "Children must be a list." }
            collect(children, into)
        }
    }

    private fun count(nodes: List<TNode>): Int = nodes.sumOf { node ->
        1 + when (node) {
            is TNode.Group -> count(node.children)
            is TNode.Repeat -> count(node.children)
            else -> 0
        }
    }

    /** What the user sees while a template is made. */
    sealed interface Stage {
        /** Text arriving: [chars] so far, in [attempt] of [MAX_ATTEMPTS]. */
        data class Writing(val attempt: Int, val chars: Int) : Stage
        data class Checking(val attempt: Int) : Stage
        /** The image model painting the cover's picture. */
        data object Painting : Stage
    }

    /** A made template: plain [json], or [json] and the [picture] it names at [src] in its package. */
    class Generated(val json: String, val picture: AiImage? = null, val src: String = PICTURE_SRC)

    /** The validated text and picture description, independent of either provider's credentials. */
    class CheckedCover internal constructor(private val json: String, internal val description: String) {
        internal fun withImage(image: AiImage): Generated {
            val src = PICTURE_SRC.substringBeforeLast('.') + "." + image.extension
            return Generated(if (src == PICTURE_SRC) json else renameImage(json, src), image, src)
        }
    }

    data class Turn(val role: String, val text: String)
    class Invalid(val reason: String) : IllegalStateException(reason)

    /** Only a rejected template is sent for correction. An image request is made at most once. */
    suspend fun generate(
        request: String,
        kind: TemplateKind,
        stage: suspend (Stage) -> Unit,
        paint: (suspend (String) -> AiImage)?,
        onCoverChecked: (CheckedCover) -> Unit = {},
        write: suspend (List<Turn>, Int) -> String,
    ): Generated {
        val ask = request.trim()
        require(ask.length in 1..MAX_REQUEST)
        val picture = paint != null && kind == TemplateKind.COVER
        val messages = mutableListOf(Turn("user", ask))
        var reason = ""
        for (attempt in 1..MAX_ATTEMPTS) {
            stage(Stage.Writing(attempt, 0))
            val text = write(messages.toList(), attempt)
            stage(Stage.Checking(attempt))
            var checked: Pair<String, String?>? = null
            reason = try {
                val json = extract(text) ?: throw IllegalArgumentException("No template JSON was found in the reply.")
                val description = if (picture) extractPrompt(text) ?: throw IllegalArgumentException("No picture description was found: give it in a ```prompt block.") else null
                checked = check(json, kind, picture) to description
                ""
            } catch (e: IllegalArgumentException) { e.message.orEmpty() }
            checked?.let { (json, description) ->
                if (description == null) return Generated(json)
                // Painted once, after the template holds; a failure here is the image service's, not the model's to fix.
                stage(Stage.Painting)
                val cover = CheckedCover(json, description)
                onCoverChecked(cover)
                return cover.withImage(requireNotNull(paint)(description))
            }
            messages += Turn("assistant", text.ifBlank { "(empty reply)" })
            messages += Turn("user", "That template cannot be used. $reason Reply with the complete corrected template" +
                (if (picture) " in one ```json block and the picture's description in one ```prompt block." else " in one ```json block."))
        }
        throw Invalid(reason)
    }

    // Replace only src tokens, including paths escaped by the model. Do not edit titles or labels.
    private fun renameImage(json: String, src: String): String {
        val input = JsonPull(json)
        var copied = 0
        return buildString {
            while (true) {
                when (input.peek()) {
                    JsonPull.Token.BEGIN_OBJECT -> input.beginObject()
                    JsonPull.Token.BEGIN_ARRAY -> input.beginArray()
                    JsonPull.Token.END_OBJECT -> input.endObject()
                    JsonPull.Token.END_ARRAY -> input.endArray()
                    JsonPull.Token.NAME -> {
                        if (input.nextName() != "src" || input.peek() != JsonPull.Token.STRING) continue
                        val start = input.position.toInt()
                        if (input.nextString() != PICTURE_SRC) continue
                        append(json, copied, start).append('"').append(src).append('"')
                        copied = input.position.toInt()
                    }
                    JsonPull.Token.END_DOCUMENT -> break
                    else -> input.skipValue()
                }
            }
            append(json, copied, json.length)
        }
    }
}
