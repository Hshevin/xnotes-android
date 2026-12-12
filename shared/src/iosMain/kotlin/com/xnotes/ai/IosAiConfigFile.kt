package com.xnotes.ai

import com.xnotes.format.JsonPullException
import com.xnotes.kio.Uuids

object IosAiConfigFile {
    const val VERSION = 1
    const val REDACTED_KEY = "***REDACTED***"

    enum class ImportMode { MERGE, REPLACE }

    data class ImportedAiConfig(
        val settings: AiSettings,
        val keysToSave: Map<String, String>,
        val keysToDelete: Set<String>,
    )

    private val ALLOWED_TOKEN_FIELDS = setOf("", "max_tokens", "max_completion_tokens")

    private fun invalid(field: String): Nothing =
        throw IllegalArgumentException("Invalid config field: $field")

    private fun strictString(obj: AiJsonObject, name: String, fallback: String = ""): String {
        if (!obj.has(name)) return fallback
        return obj.opt(name) as? String ?: invalid(name)
    }

    private fun strictStringAlias(obj: AiJsonObject, primary: String, alias: String, fallback: String = ""): String = when {
        obj.has(primary) -> obj.opt(primary) as? String ?: invalid(primary)
        obj.has(alias) -> obj.opt(alias) as? String ?: invalid(alias)
        else -> fallback
    }

    private fun strictInt(obj: AiJsonObject, name: String, fallback: Int): Int {
        if (!obj.has(name)) return fallback
        val v = obj.opt(name) as? Long ?: invalid(name)
        if (v !in Int.MIN_VALUE..Int.MAX_VALUE) invalid(name)
        return v.toInt()
    }

    private fun strictBool(obj: AiJsonObject, name: String, fallback: Boolean): Boolean {
        if (!obj.has(name)) return fallback
        return obj.opt(name) as? Boolean ?: invalid(name)
    }

    private fun strictStrings(obj: AiJsonObject, name: String, fallback: List<String>): List<String> {
        if (!obj.has(name)) return fallback
        val arr = obj.arrayOrNull(name) ?: invalid(name)
        return buildList(arr.size) {
            for (i in 0 until arr.size) {
                val s = arr.opt(i) as? String ?: invalid(name)
                add(s)
            }
        }
    }

    private fun writeLevelsObject(out: AiJsonBuilder, levels: Map<String, String>) {
        out.name("thinkingLevels").beginObject()
        for ((level, payload) in levels) {
            val validated = IosAiThinking.validatePayload(level, payload)
            out.name(level).writeAny(validated)
        }
        out.endObject()
    }

    fun exportJson(
        settings: AiSettings,
        keyLookup: (String) -> String,
        includeKeys: Boolean = false,
        includeEffectiveThinking: Boolean = true,
    ): String {
        val out = AiJsonBuilder(indent = 2).beginObject()
            .name("version").value(VERSION)
            .name("defaultProvider").value(settings.activeProviderId ?: settings.providers.firstOrNull()?.id.orEmpty())
            .name("defaultModel").value(settings.resolvedModel())
            .name("defaultEffort").value(settings.thinkingEffort)
            .name("maxTokens").value(settings.maxTokens)
            .name("instructions").value(settings.systemPrompt)
            .name("attachPdfByDefault").value(settings.attachPdfByDefault)
            .name("imageProvider").value(settings.imageProviderId)
            .name("imageModel").value(settings.imageModel)
            .name("providers").beginArray()

        for (p in settings.providers) {
            val rawKey = keyLookup(p.id).trim()
            val exportedKey = if (includeKeys || rawKey.isEmpty()) rawKey else REDACTED_KEY
            val api = if (p.protocol == AiApiProtocol.OPENAI_RESPONSES) "responses" else "chat"
            val levels = p.thinkingLevels
                ?: if (includeEffectiveThinking) IosAiThinking.defaultLevels(p.thinkingFormat, p.baseUrl) else null

            out.beginObject()
                .name("id").value(p.id)
                .name("name").value(p.name.trim())
                .name("url").value(p.baseUrl.trim())
                .name("key").value(exportedKey)
                .name("protocol").value(p.protocol.id)
                .name("api").value(api)
                .name("models").beginArray()
            for (m in p.modelChoices) out.value(m)
            out.endArray()
                .name("imageModels").beginArray()
            for (m in p.imageChoices) out.value(m)
            out.endArray()
                .name("thinkingFormat").value(p.thinkingFormat)
            if (levels != null) {
                writeLevelsObject(out, levels)
            }
            out.name("modelOverrides").beginObject()
            for ((model, override) in p.modelOverrides) {
                out.name(model).beginObject()
                    .name("tokenField").value(override.tokenField)
                override.thinkingLevels?.let { mLevels ->
                    writeLevelsObject(out, mLevels)
                }
                out.endObject()
            }
            out.endObject()
                .endObject()
        }

        out.endArray().endObject()
        return out.toString()
    }

    private fun readAndValidateLevels(obj: AiJsonObject, fallback: Map<String, String>?): Map<String, String>? {
        if (!obj.has("thinkingLevels")) return fallback
        if (obj.opt("thinkingLevels") == null) return null
        val levelsObj = obj.objOrNull("thinkingLevels") ?: invalid("thinkingLevels")
        require(levelsObj.fields.size <= IosAiThinking.MAX_CUSTOM_LEVELS) {
            "Too many custom thinking levels (max ${IosAiThinking.MAX_CUSTOM_LEVELS})"
        }
        val result = linkedMapOf<String, String>()
        for ((level, rawVal) in levelsObj.fields) {
            require(level.isNotEmpty() && IosAiThinking.isValidLevelName(level)) {
                "Invalid thinking level name: '$level'"
            }
            val payloadStr = when (rawVal) {
                is String -> rawVal
                is AiJsonObject -> AiJsonBuilder().writeAny(rawVal).toString()
                else -> throw IllegalArgumentException("Invalid thinking payload for '$level': expected JSON object")
            }
            IosAiThinking.validatePayload(level, payloadStr)
            result[level] = payloadStr
        }
        return result
    }

    private fun readAndValidateOverrides(obj: AiJsonObject, fallback: Map<String, AiModelOverride>): Map<String, AiModelOverride> {
        if (!obj.has("modelOverrides")) return fallback
        val entries = obj.objOrNull("modelOverrides") ?: invalid("modelOverrides")
        val result = linkedMapOf<String, AiModelOverride>()
        for ((model, rawEntry) in entries.fields) {
            val entry = rawEntry as? AiJsonObject ?: invalid("modelOverrides")
            val tokenField = strictString(entry, "tokenField", "")
            require(tokenField in ALLOWED_TOKEN_FIELDS) { "Invalid tokenField: '$tokenField'" }
            val levels = readAndValidateLevels(entry, null)
            result[model] = AiModelOverride(tokenField = tokenField, thinkingLevels = levels)
        }
        return result
    }

    fun origin(url: String): String? = parseEndpointIdentity(url)?.first

    private fun parseEndpointIdentity(rawUrl: String): Pair<String, String>? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val validated = runCatching { validateBaseUrl(trimmed) }.getOrNull() ?: return null
        val rest = validated.normalizedBase.substringAfter("://")
        val slashIdx = rest.indexOf('/')
        val authority = if (slashIdx < 0) rest else rest.substring(0, slashIdx)
        val rawPath = if (slashIdx < 0) "" else rest.substring(slashIdx)
        val defaultPort = if (validated.scheme == "http") 80 else 443
        val port = if (authority.startsWith('[')) {
            val afterBracket = authority.substringAfter(']', "")
            if (afterBracket.startsWith(':')) afterBracket.substring(1).toIntOrNull() ?: defaultPort else defaultPort
        } else {
            if (':' in authority) authority.substringAfter(':').toIntOrNull() ?: defaultPort else defaultPort
        }
        val cleanPath = rawPath.trimEnd('/').removeSuffix("/chat/completions").removeSuffix("/responses")
        return "${validated.scheme}://${validated.host}:$port" to cleanPath
    }

    private fun jsonEquals(a: Any?, b: Any?): Boolean = when {
        a === b -> true
        a is AiJsonObject && b is AiJsonObject ->
            a.fields.size == b.fields.size && a.fields.all { (k, v) -> b.has(k) && jsonEquals(v, b.opt(k)) }
        a is AiJsonArray && b is AiJsonArray ->
            a.size == b.size && (0 until a.size).all { i -> jsonEquals(a.opt(i), b.opt(i)) }
        a is Number && b is Number -> a.toDouble() == b.toDouble() && a.toString() == b.toString()
        else -> a == b
    }

    private fun sameThinkingLevels(a: Map<String, String>, b: Map<String, String>): Boolean {
        if (a.size != b.size || a.keys != b.keys) return false
        return a.entries.all { (level, payload) ->
            val expected = b[level] ?: return@all false
            runCatching {
                jsonEquals(IosAiThinking.validatePayload(level, payload), IosAiThinking.validatePayload(level, expected))
            }.getOrDefault(false)
        }
    }

    private fun hasExpandedDefaults(provider: AiProviderConfig): Boolean {
        val levels = provider.thinkingLevels ?: return false
        val defaults = IosAiThinking.defaultLevels(provider.thinkingFormat, provider.baseUrl)
        if (sameThinkingLevels(levels, defaults)) return true
        if (!IosAiThinking.isToggleOnly(provider.thinkingFormat, provider.baseUrl)) return false
        val legacy = IosAiThinking.GRADED_LEVELS.associateWith { level ->
            defaults.getValue(if (level == IosAiThinking.OFF) IosAiThinking.OFF else IosAiThinking.ON)
        }
        return sameThinkingLevels(levels, legacy)
    }

    private fun resolveProtocol(entry: AiJsonObject, url: String, previous: AiProviderConfig?): AiApiProtocol {
        if (entry.has("protocol")) {
            val protoId = strictString(entry, "protocol").trim()
            return AiApiProtocol.entries.firstOrNull { it.id == protoId }
                ?: throw IllegalArgumentException("Invalid protocol: '$protoId'")
        }
        if (entry.has("api")) {
            val api = strictString(entry, "api").trim().lowercase()
            return when (api) {
                "responses" -> AiApiProtocol.OPENAI_RESPONSES
                "chat" -> AiApiProtocol.OPENAI_CHAT
                "auto", "" -> if (extractHost(url) == "api.openai.com") AiApiProtocol.OPENAI_RESPONSES else AiApiProtocol.OPENAI_CHAT
                else -> throw IllegalArgumentException("Invalid api: '$api'")
            }
        }
        return previous?.protocol
            ?: if (extractHost(url) == "api.openai.com") AiApiProtocol.OPENAI_RESPONSES else AiApiProtocol.OPENAI_CHAT
    }

    fun parseAndApply(
        rawJson: String,
        existing: AiSettings,
        existingKeys: (String) -> String,
        defaultInstructions: String,
        mode: ImportMode = ImportMode.REPLACE,
    ): ImportedAiConfig {
        val parsedRoot = try {
            parseAiJsonStrict(rawJson)
        } catch (e: JsonPullException) {
            throw IllegalArgumentException("Invalid config JSON: ${e.message ?: "malformed JSON"}")
        }
        val root = parsedRoot as? AiJsonObject ?: invalid("root object")

        val version = strictInt(root, "version", VERSION)
        require(version == VERSION) { "Unsupported config version: $version" }

        val merging = mode == ImportMode.MERGE
        val base = if (merging) existing else AiSettings(systemPrompt = defaultInstructions)
        val topMaxTokens = strictInt(root, "maxTokens", base.maxTokens)
        require(topMaxTokens in IosAiDefaults.MIN_MAX_TOKENS..IosAiDefaults.MAX_MAX_TOKENS) {
            "maxTokens must be between ${IosAiDefaults.MIN_MAX_TOKENS} and ${IosAiDefaults.MAX_MAX_TOKENS}"
        }
        val instructions = strictStringAlias(root, "instructions", "systemPrompt", base.systemPrompt)
        require(instructions.length <= IosAiDefaults.MAX_INSTRUCTIONS) {
            "Instructions exceed maximum length (${IosAiDefaults.MAX_INSTRUCTIONS})"
        }

        val providers = linkedMapOf<String, AiProviderConfig>()
        if (merging) {
            existing.providers.associateByTo(providers) { it.id }
        }
        val keysToSave = linkedMapOf<String, String>()
        val keysToDelete = linkedSetOf<String>()

        if (root.has("providers")) {
            val entries = root.arrayOrNull("providers") ?: invalid("providers")
            require(entries.size <= IosAiDefaults.MAX_PROVIDERS) {
                "Too many providers (max ${IosAiDefaults.MAX_PROVIDERS})"
            }
            val seen = mutableSetOf<String>()
            for (index in 0 until entries.size) {
                val entry = entries.objOrNull(index) ?: invalid("providers")
                val id = if (entry.has("id")) strictString(entry, "id") else Uuids.random()
                require(id.isNotBlank() && seen.add(id)) { "Invalid or duplicate provider ID" }

                val previous = existing.providers.firstOrNull { it.id == id }
                val mergePrev = if (merging) previous else null

                val name = strictString(entry, "name", mergePrev?.name.orEmpty()).trim()
                val url = strictStringAlias(entry, "url", "baseUrl", mergePrev?.baseUrl.orEmpty()).trim()
                if (url.isNotEmpty()) {
                    validateBaseUrl(url)
                }

                val protocol = resolveProtocol(entry, url, mergePrev)
                val models = strictStrings(entry, "models", mergePrev?.models.orEmpty())
                    .map(String::trim).filter(String::isNotEmpty).distinct()
                val imageModels = strictStrings(entry, "imageModels", mergePrev?.imageModels.orEmpty())
                    .map(String::trim).filter(String::isNotEmpty).distinct()
                require(models.size <= IosAiDefaults.MAX_MODELS && imageModels.size <= IosAiDefaults.MAX_MODELS) {
                    "Too many models (max ${IosAiDefaults.MAX_MODELS})"
                }
                require((models + imageModels).all { it.length <= 200 && '\n' !in it && '\r' !in it }) {
                    "Invalid model name"
                }

                val explicitDefaultModel = if (entry.has("defaultModel")) strictString(entry, "defaultModel").trim() else null
                val defaultModel = when {
                    explicitDefaultModel != null -> explicitDefaultModel
                    mergePrev != null && mergePrev.defaultModel.trim().isNotEmpty() &&
                        (models.isEmpty() || mergePrev.defaultModel.trim() in models) -> mergePrev.defaultModel.trim()
                    else -> models.firstOrNull().orEmpty()
                }.ifEmpty { models.firstOrNull().orEmpty() }
                require(defaultModel.length <= 200 && '\n' !in defaultModel && '\r' !in defaultModel) {
                    "Invalid defaultModel"
                }

                val thinkingFormat = strictString(
                    entry,
                    "thinkingFormat",
                    mergePrev?.thinkingFormat ?: IosAiThinking.AUTO,
                ).trim().lowercase()
                require(thinkingFormat in IosAiThinking.FORMATS) {
                    "Invalid thinkingFormat: '$thinkingFormat'"
                }

                val providerMaxTokens = if (entry.has("maxTokens")) {
                    strictInt(entry, "maxTokens", topMaxTokens)
                } else {
                    mergePrev?.maxTokens ?: topMaxTokens
                }
                require(providerMaxTokens in IosAiDefaults.MIN_MAX_TOKENS..IosAiDefaults.MAX_MAX_TOKENS) {
                    "Provider maxTokens must be between ${IosAiDefaults.MIN_MAX_TOKENS} and ${IosAiDefaults.MAX_MAX_TOKENS}"
                }

                val thinkingLevels = readAndValidateLevels(entry, mergePrev?.thinkingLevels)
                val modelOverrides = readAndValidateOverrides(entry, mergePrev?.modelOverrides.orEmpty())

                val parsedProvider = AiProviderConfig(
                    id = id,
                    name = name,
                    protocol = protocol,
                    baseUrl = url,
                    models = models,
                    defaultModel = defaultModel,
                    thinkingFormat = thinkingFormat,
                    maxTokens = providerMaxTokens,
                    imageModels = imageModels,
                    thinkingLevels = thinkingLevels,
                    modelOverrides = modelOverrides,
                )
                val finalProvider = if (previous?.thinkingLevels == null && hasExpandedDefaults(parsedProvider)) {
                    parsedProvider.copy(thinkingLevels = null)
                } else {
                    parsedProvider
                }
                providers[id] = finalProvider

                val importedKey = if (entry.has("key")) strictString(entry, "key").trim() else ""
                if (importedKey.isEmpty() || importedKey == REDACTED_KEY) {
                    val endpoint = parseEndpointIdentity(finalProvider.baseUrl)
                    val preservedKey = if (endpoint != null) {
                        val prevKey = previous?.let { existingKeys(it.id).trim() }.orEmpty()
                        if (previous != null && prevKey.isNotEmpty() && parseEndpointIdentity(previous.baseUrl)?.first == endpoint.first) {
                            prevKey
                        } else {
                            existing.providers.singleOrNull { p ->
                                parseEndpointIdentity(p.baseUrl) == endpoint && existingKeys(p.id).trim().isNotEmpty()
                            }?.let { existingKeys(it.id).trim() }.orEmpty()
                        }
                    } else {
                        ""
                    }
                    if (preservedKey.isNotEmpty()) {
                        keysToSave[id] = preservedKey
                    } else if (existingKeys(id).trim().isNotEmpty()) {
                        keysToDelete += id
                    }
                } else {
                    require('\n' !in importedKey && '\r' !in importedKey) {
                        "API key contains invalid characters"
                    }
                    // A revealed export may still contain the old secret after its URL was edited.
                    require(existing.providers.none { old ->
                        origin(old.baseUrl) != origin(finalProvider.baseUrl) && existingKeys(old.id).trim() == importedKey
                    }) { "API key belongs to a different server" }
                    keysToSave[id] = importedKey
                }
            }
        }

        require(providers.size <= IosAiDefaults.MAX_PROVIDERS) {
            "Too many providers (max ${IosAiDefaults.MAX_PROVIDERS})"
        }

        for (old in existing.providers) {
            if (old.id !in providers) {
                keysToDelete += old.id
            }
        }
        keysToDelete.removeAll(keysToSave.keys)

        val defaultProvider = strictStringAlias(
            root,
            "defaultProvider",
            "activeProviderId",
            base.activeProviderId.orEmpty(),
        ).trim().ifEmpty { null }
        val defaultModel = strictStringAlias(root, "defaultModel", "activeModel", base.activeModel).trim()
        val hasExplicitEffort = root.has("defaultEffort") || root.has("thinkingEffort")
        val defaultEffort = strictStringAlias(root, "defaultEffort", "thinkingEffort", base.thinkingEffort).trim()
        val attachPdfByDefault = strictBool(root, "attachPdfByDefault", base.attachPdfByDefault)
        val imageProvider = strictStringAlias(root, "imageProvider", "imageProviderId", base.imageProviderId).trim()
        val imageModel = strictString(root, "imageModel", base.imageModel).trim()

        val imported = AiSettings(
            providers = providers.values.toList(),
            activeProviderId = defaultProvider,
            activeModel = defaultModel,
            thinkingEffort = defaultEffort,
            systemPrompt = instructions,
            maxTokens = topMaxTokens,
            attachPdfByDefault = attachPdfByDefault,
            imageProviderId = imageProvider,
            imageModel = imageModel,
        )
        val routed = imported.withValidDefault()
        if (hasExplicitEffort && defaultEffort.isNotEmpty()) {
            require(IosAiThinking.normalizeEffort(defaultEffort, routed.availableEfforts()).isNotEmpty()) {
                "Invalid thinking effort: '$defaultEffort'"
            }
        }
        return ImportedAiConfig(
            settings = routed,
            keysToSave = keysToSave,
            keysToDelete = keysToDelete,
        )
    }
}
