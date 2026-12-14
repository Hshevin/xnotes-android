@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.ai

import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import com.xnotes.kio.atomicWrite
import com.xnotes.kio.Uuids
import kotlinx.cinterop.*
import okio.FileSystem
import okio.Path
import platform.CoreFoundation.*
import platform.Foundation.*
import platform.Security.*

interface AiKeyStore {
    fun get(providerId: String): String?
    fun set(providerId: String, apiKey: String)
    fun delete(providerId: String)
}

/** CF copies/retains every inserted key and value through the CFType callbacks. */
private inline fun <R> cfDictionary(use: (CFMutableDictionaryRef) -> R): R {
    val dict = checkNotNull(
        CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
    )
    try {
        return use(dict)
    } finally {
        CFRelease(dict)
    }
}

private fun CFMutableDictionaryRef.putObject(key: CFStringRef?, value: Any) {
    val retained = checkNotNull(CFBridgingRetain(value))
    try {
        CFDictionarySetValue(this, key, retained)
    } finally {
        CFRelease(retained)
    }
}

class KeychainAiKeyStore(private val service: String = "com.xnotes.ipad.ai") : AiKeyStore {
    private inline fun <T> query(providerId: String, block: (CFMutableDictionaryRef) -> T): T = cfDictionary { dict ->
        CFDictionarySetValue(dict, kSecClass, kSecClassGenericPassword)
        dict.putObject(kSecAttrService, service)
        dict.putObject(kSecAttrAccount, providerId)
        block(dict)
    }

    override fun get(providerId: String): String? {
        if (providerId.isBlank()) return null
        return query(providerId) { dict ->
            CFDictionarySetValue(dict, kSecReturnData, kCFBooleanTrue)
            CFDictionarySetValue(dict, kSecMatchLimit, kSecMatchLimitOne)
            memScoped {
                val result = alloc<CFTypeRefVar>()
                if (SecItemCopyMatching(dict, result.ptr) != errSecSuccess) return@memScoped null
                val data = CFBridgingRelease(result.value) as? NSData ?: return@memScoped null
                if (data.length == 0uL) return@memScoped ""
                runCatching {
                    val bytes = data.bytes?.reinterpret<ByteVar>()?.readBytes(data.length.toInt()) ?: return@runCatching null
                    bytes.decodeToString(throwOnInvalidSequence = true)
                }.getOrNull()
            }
        }
    }

    override fun set(providerId: String, apiKey: String) {
        require(providerId.isNotBlank()) { "providerId must not be blank" }
        val bytes = apiKey.encodeToByteArray()
        val data = bytes.usePinned {
            NSData.create(bytes = if (bytes.isEmpty()) null else it.addressOf(0), length = bytes.size.convert())
        }
        query(providerId) { dict ->
            cfDictionary { changes ->
                changes.putObject(kSecValueData, data)
                CFDictionarySetValue(changes, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                var status = SecItemUpdate(dict, changes)
                if (status == errSecItemNotFound) {
                    dict.putObject(kSecValueData, data)
                    CFDictionarySetValue(dict, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                    status = SecItemAdd(dict, null)
                }
                check(status == errSecSuccess) { "Keychain update failed ($status)" }
            }
        }
    }

    override fun delete(providerId: String) {
        if (providerId.isBlank()) return
        query(providerId) { dict ->
            val status = SecItemDelete(dict)
            check(status == errSecSuccess || status == errSecItemNotFound) { "Keychain deletion failed ($status)" }
        }
    }
}

class IosAiStore(
    private val fs: FileSystem,
    private val aiDir: Path,
    val keys: AiKeyStore = KeychainAiKeyStore(),
    val pdfs: AiPdfFiles = AiPdfFiles(fs, aiDir / "pdfs"),
    private val searchKeys: AiKeyStore = KeychainAiKeyStore("com.xnotes.ipad.ai.search"),
) {
    private val lock = CoreLock()
    private val configFile: Path get() = aiDir / "config.json"
    private val sessionsFile: Path get() = aiDir / "sessions.json"

    fun searchKey(): String = searchKeys.get("deepseek").orEmpty()

    fun setSearchKey(value: String) {
        val key = value.trim()
        require(key.none { it.isISOControl() })
        if (key.isBlank()) searchKeys.delete("deepseek") else searchKeys.set("deepseek", key)
    }

    fun loadSettings(): AiSettings = lock.locked { loadSettingsLocked() }

    fun saveSettings(settings: AiSettings) = lock.locked { saveSettingsLocked(settings) }

    var damagedHistory = false
        private set
    private var historyWritable = true

    fun loadSessions(): List<AiChatSession> = lock.locked {
        val bytes = try {
            fs.read(sessionsFile) { readByteArray() }
        } catch (_: okio.FileNotFoundException) {
            return@locked emptyList()
        } catch (_: Exception) {
            damagedHistory = true
            historyWritable = false
            return@locked emptyList()
        }
        try {
            decodeSessions(bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) {
            damagedHistory = true
            // Keep the exact bytes out of the next atomic replacement, even on repeated corruption.
            historyWritable = runCatching {
                fs.atomicMove(sessionsFile, aiDir / "sessions-damaged-${Uuids.random()}.json")
            }.isSuccess
            emptyList()
        }
    }

    fun saveSessions(sessions: List<AiChatSession>) = lock.locked {
        check(historyWritable)
        fs.createDirectories(aiDir)
        val json = encodeSessions(sessions)
        atomicWrite(fs, sessionsFile) { it.writeUtf8(json) }
    }

    fun deleteProvider(providerId: String) = lock.locked {
        val current = loadSettingsLocked()
        val remaining = current.providers.filterNot { it.id == providerId }
        val activeChanged = current.activeProviderId == providerId
        val nextActiveId = if (activeChanged) {
            remaining.firstOrNull()?.id
        } else {
            current.activeProviderId?.takeIf { id -> remaining.any { it.id == id } } ?: remaining.firstOrNull()?.id
        }
        val nextModel = if (activeChanged) "" else current.activeModel
        val clearImage = current.imageProviderId == providerId
        saveSettingsLocked(
            current.copy(
                providers = remaining,
                activeProviderId = nextActiveId,
                activeModel = nextModel,
                imageProviderId = if (clearImage) "" else current.imageProviderId,
                imageModel = if (clearImage) "" else current.imageModel,
            )
        )
        keys.delete(providerId)
    }

    fun clearAll() = lock.locked {
        setSearchKey("")
        val current = loadSettingsLocked()
        for (p in current.providers) {
            keys.delete(p.id)
        }
        saveSettingsLocked(AiSettings())
    }

    private fun loadSettingsLocked(): AiSettings {
        if (fs.metadataOrNull(configFile) == null) return AiSettings()
        return runCatching {
            val text = fs.read(configFile) { readByteArray() }.decodeToString(throwOnInvalidSequence = true)
            decodeSettings(text)
        }.getOrElse { AiSettings() }
    }

    private fun saveSettingsLocked(settings: AiSettings) {
        fs.createDirectories(aiDir)
        val json = encodeSettings(settings)
        atomicWrite(fs, configFile) { it.writeUtf8(json) }
    }

    private companion object {
        const val VERSION = 1

        fun encodeSettings(settings: AiSettings): String {
            val out = AiJsonBuilder().beginObject()
                .name("version").value(VERSION)
                .name("activeModel").value(settings.activeModel)
                .name("thinkingEffort").value(settings.thinkingEffort)
                .name("systemPrompt").value(settings.systemPrompt)
                .name("maxTokens").value(settings.maxTokens)
                .name("attachPdfByDefault").value(settings.attachPdfByDefault)
                .name("imageProviderId").value(settings.imageProviderId)
                .name("imageModel").value(settings.imageModel)
            if (settings.activeProviderId != null) {
                out.name("activeProviderId").value(settings.activeProviderId)
            }
            out.name("providers").beginArray()
            for (p in settings.providers) {
                out.beginObject()
                    .name("id").value(p.id)
                    .name("name").value(p.name)
                    .name("protocol").value(p.protocol.id)
                    .name("baseUrl").value(p.baseUrl)
                    .name("models").beginArray()
                for (m in p.models) out.value(m)
                out.endArray()
                    .name("defaultModel").value(p.defaultModel)
                    .name("thinkingFormat").value(p.thinkingFormat)
                    .name("maxTokens").value(p.maxTokens)
                    .name("imageModels").beginArray()
                for (m in p.imageModels) out.value(m)
                out.endArray()
                p.thinkingLevels?.let { levels ->
                    out.name("thinkingLevels").beginObject()
                    for ((level, payload) in levels) {
                        out.name(level).value(payload)
                    }
                    out.endObject()
                }
                if (p.modelOverrides.isNotEmpty()) {
                    out.name("modelOverrides").beginObject()
                    for ((model, override) in p.modelOverrides) {
                        out.name(model).beginObject()
                            .name("tokenField").value(override.tokenField)
                        override.thinkingLevels?.let { levels ->
                            out.name("thinkingLevels").beginObject()
                            for ((level, payload) in levels) {
                                out.name(level).value(payload)
                            }
                            out.endObject()
                        }
                        out.endObject()
                    }
                    out.endObject()
                }
                out.endObject()
            }
            out.endArray().endObject()
            return out.toString()
        }

        private fun decodeThinkingLevels(obj: AiJsonObject): Map<String, String>? {
            if (!obj.has("thinkingLevels")) return null
            val levelsObj = obj.objOrNull("thinkingLevels") ?: return null
            val result = linkedMapOf<String, String>()
            for ((level, rawVal) in levelsObj.fields) {
                if (level.isEmpty()) continue
                when (rawVal) {
                    is String -> result[level] = rawVal
                    is AiJsonObject -> result[level] = AiJsonBuilder().writeAny(rawVal).toString()
                }
            }
            return result
        }

        private fun decodeModelOverrides(obj: AiJsonObject): Map<String, AiModelOverride> {
            val overridesObj = obj.objOrNull("modelOverrides") ?: return emptyMap()
            val result = linkedMapOf<String, AiModelOverride>()
            for ((model, rawEntry) in overridesObj.fields) {
                val entry = rawEntry as? AiJsonObject ?: continue
                if (model.isBlank()) continue
                result[model] = AiModelOverride(
                    tokenField = entry.string("tokenField"),
                    thinkingLevels = decodeThinkingLevels(entry),
                )
            }
            return result
        }

        fun decodeSettings(text: String): AiSettings {
            val root = parseAiJson(text) as? AiJsonObject ?: return AiSettings()
            val providersArr = root.arrayOrNull("providers")
            val providers = buildList {
                if (providersArr != null) {
                    for (i in 0 until providersArr.size) {
                        val obj = providersArr.objOrNull(i) ?: continue
                        val id = obj.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: continue
                        val modelsArr = obj.arrayOrNull("models")
                        val models = buildList {
                            if (modelsArr != null) {
                                for (j in 0 until modelsArr.size) {
                                    modelsArr.stringOrNull(j)?.takeIf { it.isNotBlank() }?.let(::add)
                                }
                            }
                        }
                        val imageModelsArr = obj.arrayOrNull("imageModels")
                        val imageModels = buildList {
                            if (imageModelsArr != null) {
                                for (j in 0 until imageModelsArr.size) {
                                    imageModelsArr.stringOrNull(j)?.takeIf { it.isNotBlank() }?.let(::add)
                                }
                            }
                        }
                        add(
                            AiProviderConfig(
                                id = id,
                                name = obj.string("name"),
                                protocol = AiApiProtocol.fromId(obj.stringOrNull("protocol")),
                                baseUrl = obj.string("baseUrl"),
                                models = models,
                                defaultModel = obj.string("defaultModel"),
                                thinkingFormat = obj.string("thinkingFormat", "auto").ifBlank { "auto" },
                                maxTokens = (obj.intOrNull("maxTokens") ?: 4096).coerceAtLeast(1),
                                imageModels = imageModels,
                                thinkingLevels = decodeThinkingLevels(obj),
                                modelOverrides = decodeModelOverrides(obj),
                            )
                        )
                    }
                }
            }
            return AiSettings(
                providers = providers,
                activeProviderId = root.stringOrNull("activeProviderId")?.takeIf { it.isNotBlank() },
                activeModel = root.string("activeModel"),
                thinkingEffort = root.string("thinkingEffort"),
                systemPrompt = root.string("systemPrompt"),
                maxTokens = (root.intOrNull("maxTokens") ?: 4096).coerceAtLeast(1),
                attachPdfByDefault = root.booleanOrNull("attachPdfByDefault") ?: false,
                imageProviderId = root.string("imageProviderId"),
                imageModel = root.string("imageModel"),
            )
        }

        private fun AiJsonBuilder.pdf(file: AiPdf) {
            name("pdf").beginObject().name("name").value(file.name).name("id").value(file.id)
                .name("pages").value(file.pages).endObject()
        }

        private fun AiJsonObject.pdf() = objOrNull("pdf")?.let {
            AiPdf(it.string("id"), it.string("name"), it.intOrNull("pages") ?: 0)
        }

        private fun AiJsonObject.draft(): AiDraft = objOrNull("draft")?.let { item ->
            val images = item.arrayOrNull("attachments")?.elements.orEmpty().map {
                require(it is AiJsonObject)
                AiAttachment(it.string("mime"), requireNotNull(it.stringOrNull("data")), it.string("label"))
            }
            AiDraft(item.string("text"), images, item.pdf(), item.booleanOrNull("search") ?: false)
        } ?: AiDraft()

        fun encodeSessions(sessions: List<AiChatSession>): String {
            val out = AiJsonBuilder().beginObject()
                .name("version").value(VERSION)
                .name("sessions").beginArray()
            for (s in sessions) {
                out.beginObject()
                    .name("id").value(s.id)
                    .name("title").value(s.title)
                    .name("createdAtMs").value(s.createdAtMs)
                    .name("updatedAtMs").value(s.updatedAtMs)
                    .name("providerId").value(s.providerId)
                    .name("endpoint").value(s.endpoint)
                    .name("model").value(s.model)
                    .name("thinkingEffort").value(s.thinkingEffort)
                    .name("trashedAt").value(s.trashedAt)
                    .name("generating").value(s.generating)
                    .name("sourceId").value(s.sourceId)
                    .name("sourceName").value(s.sourceName)
                out.name("draft").beginObject().name("text").value(s.draft.text).name("search").value(s.draft.search)
                s.draft.pdf?.let { out.pdf(it) }
                out.name("attachments").beginArray()
                for (att in s.draft.attachments) {
                    out.beginObject().name("mime").value(att.mimeType).name("data").value(att.base64Data)
                        .name("label").value(att.label).endObject()
                }
                out.endArray().endObject().name("turns").beginArray()
                for (t in s.turns) {
                    out.beginObject()
                        .name("id").value(t.id)
                        .name("role").value(t.role)
                        .name("text").value(t.text)
                        .name("reasoning").value(t.reasoning)
                        .name("imageCount").value(t.imageCount)
                        .name("createdAtMs").value(t.createdAtMs)
                    t.pdf?.let { out.pdf(it) }
                    out.name("notices").beginArray()
                    t.notices.forEach { out.value(it.name) }
                    out.endArray().name("sources").beginArray()
                    t.sources.forEach { out.value(it) }
                    out.endArray()
                    t.error?.let { out.name("error").value(it) }
                    t.usage?.let { u ->
                        out.name("usage").beginObject()
                        u.inputTokens?.let { out.name("inputTokens").value(it) }
                        u.outputTokens?.let { out.name("outputTokens").value(it) }
                        u.totalTokens?.let { out.name("totalTokens").value(it) }
                        out.name("truncated").value(u.truncated)
                        u.finishReason?.let { out.name("finishReason").value(it) }
                        out.endObject()
                    }
                    out.endObject()
                }
                out.endArray().endObject()
            }
            out.endArray().endObject()
            return out.toString()
        }

        fun decodeSessions(text: String): List<AiChatSession> {
            val parsed = parseAiJsonStrict(text)
            val sessionsArr = when (parsed) {
                is AiJsonObject -> {
                    require(!parsed.has("version") || parsed.intOrNull("version") == VERSION)
                    parsed.arrayOrNull("sessions")
                }
                is AiJsonArray -> parsed
                else -> null
            } ?: error("Missing sessions")
            val ids = mutableSetOf<String>()
            return buildList {
                for (i in 0 until sessionsArr.size) {
                    val obj = requireNotNull(sessionsArr.objOrNull(i))
                    val id = requireNotNull(obj.stringOrNull("id"))
                    require(id.isNotBlank() && ids.add(id))
                    val turnIds = mutableSetOf<String>()
                    val turnsArr = requireNotNull(obj.arrayOrNull("turns"))
                    val turns = buildList {
                        for (j in 0 until turnsArr.size) {
                            val tObj = requireNotNull(turnsArr.objOrNull(j))
                            val tId = requireNotNull(tObj.stringOrNull("id"))
                            require(tId.isNotBlank() && turnIds.add(tId))
                            require(tObj.string("role") in listOf("assistant", "user"))
                            val uObj = tObj.objOrNull("usage")
                            val usage = uObj?.let {
                                AiUsage(
                                    inputTokens = it.intOrNull("inputTokens"),
                                    outputTokens = it.intOrNull("outputTokens"),
                                    totalTokens = it.intOrNull("totalTokens"),
                                    truncated = it.booleanOrNull("truncated") ?: false,
                                    finishReason = it.stringOrNull("finishReason"),
                                )
                            }
                            add(
                                AiTurn(
                                    id = tId,
                                    role = tObj.string("role", "user"),
                                    text = requireNotNull(tObj.stringOrNull("text")),
                                    reasoning = tObj.string("reasoning"),
                                    imageCount = (tObj.intOrNull("imageCount") ?: 0).coerceAtLeast(0),
                                    usage = usage,
                                    pdf = tObj.pdf(),
                                    notices = tObj.arrayOrNull("notices")?.elements.orEmpty().mapNotNull { code ->
                                        AiNotice.entries.firstOrNull { it.name == code }
                                    }.toSet(),
                                    sources = tObj.arrayOrNull("sources")?.elements.orEmpty().filterIsInstance<String>(),
                                    error = tObj.stringOrNull("error"),
                                    createdAtMs = tObj.longOrNull("createdAtMs") ?: 0L,
                                )
                            )
                        }
                    }
                    add(
                        AiChatSession(
                            id = id,
                            title = obj.string("title"),
                            createdAtMs = obj.longOrNull("createdAtMs") ?: 0L,
                            updatedAtMs = obj.longOrNull("updatedAtMs") ?: 0L,
                            turns = turns,
                            providerId = obj.string("providerId"),
                            endpoint = obj.string("endpoint"),
                            model = obj.string("model"),
                            thinkingEffort = obj.string("thinkingEffort"),
                            trashedAt = obj.longOrNull("trashedAt") ?: 0L,
                            draft = obj.draft(),
                            generating = obj.booleanOrNull("generating") ?: false,
                            sourceId = obj.string("sourceId"),
                            sourceName = obj.string("sourceName"),
                        )
                    )
                }
            }
        }
    }
}
