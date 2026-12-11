@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.ai

import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import com.xnotes.kio.atomicWrite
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
) {
    private val lock = CoreLock()
    private val configFile: Path get() = aiDir / "config.json"
    private val sessionsFile: Path get() = aiDir / "sessions.json"

    fun loadSettings(): AiSettings = lock.locked { loadSettingsLocked() }

    fun saveSettings(settings: AiSettings) = lock.locked { saveSettingsLocked(settings) }

    fun loadSessions(): List<AiChatSession> = lock.locked {
        if (fs.metadataOrNull(sessionsFile) == null) return@locked emptyList()
        runCatching {
            val text = fs.read(sessionsFile) { readByteArray() }.decodeToString(throwOnInvalidSequence = true)
            decodeSessions(text)
        }.getOrElse { emptyList() }
    }

    fun saveSessions(sessions: List<AiChatSession>) = lock.locked {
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
        saveSettingsLocked(
            current.copy(
                providers = remaining,
                activeProviderId = nextActiveId,
                activeModel = nextModel,
            )
        )
        keys.delete(providerId)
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
                    .endObject()
            }
            out.endArray().endObject()
            return out.toString()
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
            )
        }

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
                    .name("turns").beginArray()
                for (t in s.turns) {
                    out.beginObject()
                        .name("id").value(t.id)
                        .name("role").value(t.role)
                        .name("text").value(t.text)
                        .name("reasoning").value(t.reasoning)
                        .name("imageCount").value(t.imageCount)
                        .name("createdAtMs").value(t.createdAtMs)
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
            val parsed = parseAiJson(text)
            val sessionsArr = when (parsed) {
                is AiJsonObject -> parsed.arrayOrNull("sessions")
                is AiJsonArray -> parsed
                else -> null
            } ?: return emptyList()
            return buildList {
                for (i in 0 until sessionsArr.size) {
                    val obj = sessionsArr.objOrNull(i) ?: continue
                    val id = obj.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: continue
                    val turnsArr = obj.arrayOrNull("turns")
                    val turns = buildList {
                        if (turnsArr != null) {
                            for (j in 0 until turnsArr.size) {
                                val tObj = turnsArr.objOrNull(j) ?: continue
                                val tId = tObj.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: continue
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
                                        text = tObj.string("text"),
                                        reasoning = tObj.string("reasoning"),
                                        imageCount = (tObj.intOrNull("imageCount") ?: 0).coerceAtLeast(0),
                                        usage = usage,
                                        error = tObj.stringOrNull("error"),
                                        createdAtMs = tObj.longOrNull("createdAtMs") ?: 0L,
                                    )
                                )
                            }
                        }
                    }
                    add(
                        AiChatSession(
                            id = id,
                            title = obj.string("title"),
                            createdAtMs = obj.longOrNull("createdAtMs") ?: 0L,
                            updatedAtMs = obj.longOrNull("updatedAtMs") ?: 0L,
                            turns = turns,
                        )
                    )
                }
            }
        }
    }
}
