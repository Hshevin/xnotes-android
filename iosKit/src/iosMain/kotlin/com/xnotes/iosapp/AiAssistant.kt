@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xnotes.ai.*
import com.xnotes.iosapp.home.FilePicker
import androidx.compose.ui.uikit.LocalUIViewController
import kotlinx.coroutines.*
import okio.Path
import com.xnotes.iosapp.home.HomeState
import com.xnotes.iosapp.home.HomeMenu
import com.xnotes.iosapp.home.HomeWords
import com.xnotes.iosapp.home.LocalHome
import com.xnotes.iosapp.home.LocalOpener
import com.xnotes.iosapp.home.MenuRow
import com.xnotes.iosapp.home.NameDialog
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.storage.ios.IosStorageLocations
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import platform.Foundation.NSData
import platform.Foundation.NSDataBase64DecodingIgnoreUnknownCharacters
import platform.Foundation.NSDate
import platform.Foundation.NSOperationQueue
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIPasteboard

private const val SEARCH_MODELS_AFTER = 8

private fun decodeAttachmentPreview(base64: String): ImageBitmap? = runCatching {
    val nsData = NSData.create(base64EncodedString = base64, options = NSDataBase64DecodingIgnoreUnknownCharacters) ?: return null
    val len = nsData.length.toInt()
    if (len <= 0) return null
    val bytes = nsData.bytes?.reinterpret<ByteVar>()?.readBytes(len) ?: return null
    org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
}.getOrNull()

internal val sharedAiController: AiController by lazy {
    AiController(
        store = IosAiStore(KFiles.system, IosStorageLocations.ai),
        client = IosAiClient(),
    )
}

internal fun sameAiServer(old: String, next: String): Boolean {
    val origin = IosAiConfigFile.origin(old) ?: return false
    return origin == IosAiConfigFile.origin(next)
}

internal class AiController(
    val store: IosAiStore,
    private val client: IosAiClient = IosAiClient(),
    private val chat: AiStream = client,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    private val search: SearchTransport = client.searchTransport(),
    private val trashDays: () -> Int = { AppPreferences.trashDays },
    private val dispatchMain: (() -> Unit) -> Unit = { block -> NSOperationQueue.mainQueue.addOperationWithBlock(block) },
) {
    var settings by mutableStateOf(store.loadSettings()); private set
    private class Generation {
        var call: Job? = null
        var stage by mutableStateOf(AiStage.ANSWER)
        var text by mutableStateOf("")
        var reasoning by mutableStateOf("")
    }

    private val runs = mutableStateMapOf<String, Generation>()
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val imports = mutableStateMapOf<String, Job>()
    private val tickets = mutableMapOf<String, Any>()
    private class OpenChat(val id: String) { var active by mutableStateOf(true) }
    private val opened = mutableMapOf<String, OpenChat>()
    private fun reference(id: String) = opened.getOrPut(id) { OpenChat(id) }
    private var draftWrite: Job? = null
    /** Screenshots are not written to history; asking again can still use them until the app closes. */
    private val asked = mutableMapOf<String, List<AiAttachment>>()
    private val errors = mutableStateMapOf<String, String>()
    private var history by mutableStateOf(store.loadSessions())
    val sessions get() = history.filter { it.trashedAt == 0L }
    val trash get() = history.filter { it.trashedAt != 0L }.sortedByDescending { it.trashedAt }
    private var writeFailed by mutableStateOf(false)
    val historyNotice get() = when {
        writeFailed -> text("ai_history_write_failed")
        store.damagedHistory -> text("ai_history_damaged")
        else -> null
    }
    var hasSearchKey by mutableStateOf(runCatching { store.searchKey().isNotBlank() }.getOrDefault(false))
        private set

    fun saveSearchKey(value: String): Boolean = runCatching {
        store.setSearchKey(value)
        hasSearchKey = value.isNotBlank()
    }.isSuccess

    init {
        val restored = history.filter { it.turns.isNotEmpty() }.map { session ->
            if (!session.generating) session else session.copy(
                generating = false,
                turns = session.turns + interruptedTurn(),
            )
        }
        if (restored != history) persist(restored, keepInMemory = true)
        purgeExpired()
        if (!store.damagedHistory) store.pdfs.prune(history.flatMap { it.files() }.mapTo(mutableSetOf()) { it.id })
    }

    var testing by mutableStateOf(false); private set
    var testMessage by mutableStateOf<String?>(null); private set

    private var testCall: AiCallHandle? = null

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

    fun keyFor(providerId: String): String = store.keys.get(providerId).orEmpty()

    internal fun keyForRequest(config: AiProviderConfig, input: String): String {
        val key = input.trim()
        val previous = settings.providerOf(config.id) ?: return key
        if (key.isEmpty() || sameAiServer(previous.baseUrl, config.baseUrl)) return key
        return key.takeUnless { it == keyFor(config.id) }.orEmpty()
    }

    fun saveProvider(config: AiProviderConfig, apiKey: String, clearKeyWhenBlank: Boolean = false) {
        val cleanModels = config.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val cleanImages = config.imageModels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val resolvedDefault = config.defaultModel.trim().takeIf { it in cleanModels } ?: cleanModels.firstOrNull().orEmpty()
        val normalized = config.copy(
            name = config.name.trim().ifBlank { config.label },
            baseUrl = config.baseUrl.trim(),
            models = if (resolvedDefault.isNotEmpty() && resolvedDefault !in cleanModels) listOf(resolvedDefault) + cleanModels else cleanModels,
            defaultModel = resolvedDefault,
            imageModels = cleanImages,
        )
        val previous = settings.providerOf(normalized.id)
        val changed = previous != null && !sameAiServer(previous.baseUrl, normalized.baseUrl)
        val trimmedKey = keyForRequest(normalized, apiKey)
        if (trimmedKey.isNotEmpty()) {
            store.keys.set(normalized.id, trimmedKey)
        } else if (clearKeyWhenBlank || changed) {
            store.keys.delete(normalized.id)
        }
        val existing = settings.providers.indexOfFirst { it.id == normalized.id }
        val nextProviders = if (existing >= 0) {
            settings.providers.toMutableList().apply { this[existing] = normalized }
        } else {
            settings.providers + normalized
        }
        val activeId = settings.activeProviderId?.takeIf { id -> nextProviders.any { it.id == id } } ?: normalized.id
        val nextModel = if (activeId == normalized.id) {
            settings.activeModel.takeIf { it in normalized.models } ?: normalized.defaultModel
        } else {
            settings.activeModel
        }
        settings = settings.copy(
            providers = nextProviders,
            activeProviderId = activeId,
            activeModel = nextModel,
        ).withValidDefault()
        store.saveSettings(settings)
    }

    fun deleteProvider(providerId: String) {
        store.deleteProvider(providerId)
        settings = store.loadSettings()
    }

    fun selectProvider(providerId: String, model: String? = null) {
        val target = settings.providers.firstOrNull { it.id == providerId } ?: return
        val resolvedModel = model?.takeIf { it.isNotBlank() } ?: target.defaultModel.ifBlank { target.modelChoices.firstOrNull().orEmpty() }
        val validEffort = IosAiThinking.normalizeEffort(settings.thinkingEffort, target.availableEfforts(resolvedModel))
        settings = settings.copy(
            activeProviderId = target.id,
            activeModel = resolvedModel,
            thinkingEffort = validEffort,
        )
        store.saveSettings(settings)
    }

    fun setThinkingEffort(effort: String) {
        settings = settings.copy(thinkingEffort = effort)
        store.saveSettings(settings)
    }

    fun updateSettings(transform: (AiSettings) -> AiSettings) {
        settings = transform(settings).withValidDefault()
        store.saveSettings(settings)
    }

    fun exportConfigJson(includeKeys: Boolean = false, includeEffectiveThinking: Boolean = true): String =
        IosAiConfigFile.exportJson(
            settings = settings,
            keyLookup = ::keyFor,
            includeKeys = includeKeys,
            includeEffectiveThinking = includeEffectiveThinking,
        )

    fun applyConfigJson(
        rawJson: String,
        mode: IosAiConfigFile.ImportMode = IosAiConfigFile.ImportMode.REPLACE,
        defaultInstructions: String = defaultSystemInstructions(),
    ): Result<AiSettings> = runCatching {
        val imported = IosAiConfigFile.parseAndApply(
            rawJson = rawJson,
            existing = settings,
            existingKeys = ::keyFor,
            defaultInstructions = defaultInstructions,
            mode = mode,
        )
        for (removedId in imported.keysToDelete) {
            store.keys.delete(removedId)
        }
        for ((id, key) in imported.keysToSave) {
            if (key.isNotEmpty()) store.keys.set(id, key) else store.keys.delete(id)
        }
        settings = imported.settings
        store.saveSettings(settings)
        settings
    }

    fun clearAllSettings() {
        store.clearAll()
        hasSearchKey = false
        settings = store.loadSettings()
        testMessage = null
        errors.clear()
    }

    fun clearTestMessage() {
        testMessage = null
    }

    fun humanizeError(httpStatus: Int?, rawMessage: String): String = when {
        httpStatus == 401 || httpStatus == 403 -> fmt("ai_err_auth", httpStatus)
        httpStatus == 404 -> text("ai_err_not_found")
        httpStatus == 429 -> text("ai_err_rate_limit")
        httpStatus != null && httpStatus >= 500 -> fmt("ai_err_server", httpStatus)
        rawMessage.isNotBlank() -> rawMessage
        else -> text("ai_err_network_generic")
    }

    fun fetchModels(
        config: AiProviderConfig,
        apiKey: String,
        onResult: (Result<List<String>>) -> Unit,
    ): AiCallHandle {
        val key = keyForRequest(config, apiKey)
        return client.fetchModels(config, key) { result ->
            dispatchMain { onResult(result) }
        }
    }

    fun testConnection(config: AiProviderConfig, apiKey: String) {
        testCall?.cancel()
        val key = keyForRequest(config, apiKey)
        val model = config.defaultModel.ifBlank { config.models.firstOrNull().orEmpty() }
        testing = true
        testMessage = null
        testCall = client.testConnection(config, key, model) { ok, detail ->
            dispatchMain {
                testing = false
                testCall = null
                testMessage = if (ok) text("ai_test_ok") else fmt("ai_test_failed", detail)
            }
        }
    }

    private fun emptySession(): AiChatSession {
        val now = nowMs()
        return AiChatSession(Uuids.random(), text("ai_new_chat"), now, now)
    }

    private fun AiChatSession.files() = turns.mapNotNull { it.pdf } + listOfNotNull(draft.pdf)

    fun rename(id: String, title: String) {
        val chat = history.firstOrNull { it.id == id } ?: return
        title.trim().takeIf { it.isNotEmpty() && it != chat.title }?.let { updateSession(chat.copy(title = it.take(120)), keepInMemory = true) }
    }

    /** Chats in which every word of [query] turns up, in the title, the talk or the document's name. */
    fun find(query: String, sourceId: String? = null): List<AiChatSession> {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return sessions.filter { chat ->
            (sourceId == null || chat.sourceId == sourceId) && words.all { word ->
                chat.title.lowercase().contains(word) || chat.sourceName.lowercase().contains(word) || chat.turns.any { it.text.lowercase().contains(word) }
            }
        }
    }

    private fun invalidatePicker(id: String) {
        tickets.remove(id)
        imports.remove(id)?.cancel()
    }

    fun purgeExpired() {
        val days = trashDays()
        if (days <= 0) return
        val cutoff = nowMs() - days * 86_400_000L
        val kept = history.filter { it.trashedAt == 0L || it.trashedAt > cutoff }
        if (kept.size != history.size) {
            val removed = history.filterNot { it in kept }
            if (persist(kept)) removed.flatMap { it.files() }.forEach(store.pdfs::discard)
        }
    }

    fun deleteSession(id: String, expectedTrashedAt: Long = 0L) {
        val current = history.firstOrNull { it.id == id && it.trashedAt == expectedTrashedAt } ?: return
        val next = history.filterNot { it.id == id }.toMutableList()
        if (current.trashedAt == 0L && trashDays() != 0) {
            val run = runs[id]
            next += current.copy(trashedAt = nowMs(), generating = false,
                turns = if (run == null) current.turns else current.turns + interruptedTurn(run))
        }
        if (!persist(next)) return
        runs.remove(id)?.call?.cancel()
        if (next.none { it.id == id }) current.files().forEach(store.pdfs::discard)
        opened.remove(id)?.active = false
        invalidatePicker(id)
        errors.remove(id)
    }

    /** The selected conversation and unsent first question belong to one pane.
     * Existing drafts, stored turns, imports and running answers belong to the conversation. */
    inner class Chat(openLatest: Boolean = true, private val source: () -> Pair<String, String>? = { null }) {
        val account get() = this@AiController
        private var selected by mutableStateOf(if (openLatest) sessions.firstOrNull()?.let { reference(it.id) } else null)
        val activeSession get() = selected?.takeIf { it.active }?.let { ref -> sessions.firstOrNull { it.id == ref.id } } ?: blank
        val activeSessionId get() = activeSession.id
        private var blank by mutableStateOf(emptySession())
        val streaming get() = runs.containsKey(activeSessionId)
        val liveText get() = runs[activeSessionId]?.text.orEmpty()
        val liveReasoning get() = runs[activeSessionId]?.reasoning.orEmpty()
        val liveError get() = errors[activeSessionId]
        val liveStage get() = runs[activeSessionId]?.stage ?: AiStage.ANSWER
        var draft: String
            get() = activeSession.draft.text
            set(value) {
                changeDraft(activeSessionId, debounce = true) { it.copy(text = value.take(16_000)) }
            }
        val attachments get() = activeSession.draft.attachments
        val pdf get() = activeSession.draft.pdf
        val importing get() = activeSessionId in imports
        val useSearch get() = activeSession.draft.search
        fun toggleSearch() {
            changeDraft(activeSessionId) { it.copy(search = !it.search) }
            errors.remove(activeSessionId)
        }

        private fun changeDraft(id: String, debounce: Boolean = false, action: (AiDraft) -> AiDraft) {
            if (id == blank.id) {
                blank = blank.copy(draft = action(blank.draft))
                return
            }
            val target = sessions.firstOrNull { it.id == id } ?: return
            val updated = target.copy(draft = action(target.draft))
            if (!debounce) {
                updateSession(updated, keepInMemory = true)
            } else {
                history = history.map { if (it.id == id) updated else it }
                draftWrite?.cancel()
                draftWrite = scope.launch {
                    delay(300)
                    dispatchMain { persist(history, keepInMemory = true) }
                }
            }
        }

        fun discardEmptyDraft() {
            if (activeSessionId != blank.id) return
            invalidatePicker(blank.id)
            blank.draft.pdf?.let(store.pdfs::discard)
            errors.remove(blank.id)
            selected = null
            blank = emptySession()
        }

        fun newSession(): AiChatSession {
            if (activeSessionId == blank.id) discardEmptyDraft() else selected = null
            return blank
        }

        fun selectSession(id: String) {
            if (sessions.none { it.id == id }) return
            discardEmptyDraft()
            selected = reference(id)
        }

        fun attach(id: String, attachment: AiAttachment) {
            changeDraft(id) { it.copy(attachments = it.attachments + attachment) }
        }

        fun removeAttachment(index: Int) {
            changeDraft(activeSessionId) { it.copy(attachments = it.attachments.filterIndexed { i, _ -> i != index }) }
        }

        fun removePdf() {
            invalidatePicker(activeSessionId)
            val old = pdf
            changeDraft(activeSessionId) { it.copy(pdf = null) }
            if (!writeFailed) old?.let(store.pdfs::discard)
            errors.remove(activeSessionId)
        }

        fun pdfTicket(id: String): Any = tickets.getOrPut(id) { Any() }

        /** A picker may outlive its original draft, window, or the note supplying its PDF. */
        fun importPdf(id: String, ticket: Any, file: Path, label: String = file.name, release: () -> Unit = {}) {
            if (tickets[id] !== ticket || id in imports || id != blank.id && sessions.none { it.id == id }) { release(); return }
            errors.remove(id)
            var prepared: Result<AiPdf>? = null
            val owner = scope.launch(start = CoroutineStart.LAZY) {
                prepared = runCatching { store.pdfs.snapshot(file, label) }
            }
            owner.invokeOnCompletion { cause ->
                dispatchMain {
                    val result = prepared ?: Result.failure(cause ?: CancellationException())
                    release()
                    if (imports[id] !== owner || tickets[id] !== ticket) {
                        result.getOrNull()?.let(store.pdfs::discard)
                        if (imports[id] === owner) imports.remove(id)
                        return@dispatchMain
                    }
                    tickets.remove(id)
                    imports.remove(id)
                    result.onSuccess { pdf ->
                        var previous: AiPdf? = null
                        changeDraft(id) { previous = it.pdf; it.copy(pdf = pdf) }
                        if (!writeFailed) previous?.let(store.pdfs::discard)
                    }.onFailure { errors[id] = text("ai_pdf_failed") }
                }
            }
            imports[id] = owner
            owner.start()
        }

        /** Called by the editor that opened its chat, never by another pane's selection or a recomposition. */
        fun offerDocument(editor: InkEditor) {
            if (!settings.attachPdfByDefault || !editor.hasPdf || activeSession.turns.isNotEmpty() ||
                pdf != null || importing || chatModel.isBlank() || chatProvider?.let { keyFor(it.id) }.isNullOrBlank()) return
            attachDocument(editor)
        }

        fun attachDocument(editor: InkEditor) {
            val file = editor.session.note?.pdfFile ?: return
            if (!editor.tryAttachSurface()) return
            val id = activeSessionId
            importPdf(id, pdfTicket(id), file, editor.session.path.name.substringBeforeLast('.') + ".pdf", editor::releaseSurface)
        }

        fun restoreSession(id: String) {
            val session = trash.firstOrNull { it.id == id } ?: return
            if (updateSession(session.copy(trashedAt = 0))) selectSession(id)
        }

        // Old histories have no reliable provider identity. They require an explicit model choice.
        val chatProvider: AiProviderConfig?
            get() {
                val chat = activeSession
                if (chat.turns.isEmpty() && chat.providerId.isEmpty()) {
                    return settings.withValidDefault().activeProvider()?.takeIf { it.modelChoices.isNotEmpty() }
                }
                return settings.providerOf(chat.providerId)?.takeIf {
                    it.baseUrl.trimEnd('/') == chat.endpoint && chat.model in it.modelChoices
                }
            }
        val chatModel get() = chatProvider?.let { provider ->
            activeSession.model.ifBlank { settings.activeModel.takeIf { it in provider.modelChoices } ?: provider.defaultModel }
        }.orEmpty()
        val chatEffort get() = if (activeSession.providerId.isBlank()) settings.thinkingEffort else activeSession.thinkingEffort

        fun chooseModel(id: String, model: String, effort: String = chatEffort) {
            val provider = settings.providerOf(id)?.takeIf { model in it.modelChoices } ?: return
            val updated = activeSession.copy(providerId = id, endpoint = provider.baseUrl.trimEnd('/'), model = model,
                thinkingEffort = IosAiThinking.normalizeEffort(effort, provider.availableEfforts(model)))
            if (updated.turns.isEmpty()) blank = updated else if (!updateSession(updated)) return
            errors.remove(updated.id)
        }

        fun send(prompt: String, attachments: List<AiAttachment> = emptyList()): Boolean =
            ask(activeSession, prompt, attachments, pdf, AiDraft(search = useSearch))

        /** The chat's last question, when its answer failed or was stopped. */
        val unanswered: AiTurn? get() {
            val (question, answer) = activeSession.turns.takeLast(2).takeIf { it.size == 2 } ?: return null
            return question.takeIf { !streaming && it.role == "user" && answer.role == "assistant" && answer.error != null }
        }

        fun askAgain(): Boolean {
            val question = unanswered ?: return false
            val session = activeSession
            val images = asked[question.id].orEmpty()
            if (images.size < question.imageCount) {
                changeDraft(session.id) { it.copy(text = it.text.ifBlank { question.text }) }
                errors[session.id] = text("ai_ask_again_images")
                return false
            }
            return ask(session.copy(turns = session.turns.dropLast(2)), question.text, images, question.pdf, session.draft)
        }

        private fun ask(session: AiChatSession, prompt: String, attachments: List<AiAttachment>, pdf: AiPdf?, draftAfter: AiDraft): Boolean {
            if (streaming || importing) return false
            val trimmed = prompt.trim()
            if (trimmed.isEmpty() && attachments.isEmpty() && pdf == null) return false
            val origin = if (session.turns.isEmpty() && session.sourceId.isEmpty()) source() else null
            val id = session.id
            val provider = chatProvider
            val model = chatModel
            if (provider == null || model.isBlank()) {
                errors[id] = text(if (settings.providers.isEmpty()) "ai_need_provider" else "ai_need_model")
                return false
            }
            val key = keyFor(provider.id)
            if (key.isBlank()) {
                errors[id] = text("ai_need_key")
                return false
            }
            val now = nowMs()
            val searchKey = if (useSearch) runCatching { store.searchKey() }.getOrNull() else null
            if (useSearch && searchKey.isNullOrBlank()) {
                errors[id] = text("ai_search_needs_key")
                return false
            }
            val question = AiTurn(Uuids.random(), "user", trimmed, imageCount = attachments.size,
                createdAtMs = now, pdf = pdf)
            val updated = session.copy(
                providerId = provider.id, endpoint = provider.baseUrl.trimEnd('/'), model = model,
                thinkingEffort = chatEffort, generating = true,
                title = if (session.turns.isEmpty() && trimmed.isNotEmpty()) trimmed.replace('\n', ' ').take(28) else session.title,
                updatedAtMs = now, turns = session.turns + question, draft = draftAfter,
                sourceId = origin?.first ?: session.sourceId, sourceName = origin?.second ?: session.sourceName,
            )
            if (!updateSession(updated)) return false
            if (attachments.isNotEmpty()) asked[question.id] = attachments
            if (id == blank.id) {
                selected = reference(id)
                blank = emptySession()
            }
            invalidatePicker(id)
            errors.remove(id)
            val messages = buildList {
                for ((q, a) in session.turns.zipWithNext()) {
                    if (q.role != "user" || a.role != "assistant" || q.error != null || a.error != null || a.text.isBlank()) continue
                    add(AiRequestMessage("user", q.text + (q.pdf?.let { "\nPDF: ${it.id}" } ?: "")))
                    add(AiRequestMessage("assistant", a.text))
                }
                add(AiRequestMessage(role = "user", text = trimmed, attachments = attachments))
            }
            val run = Generation()
            runs[id] = run
            val request = AiAsk(provider, key, model, settings.systemPrompt, messages, updated.thinkingEffort,
                settings.maxTokens.takeIf { it > 0 } ?: provider.maxTokens)
            val permittedFiles = updated.turns.filter { it.role == "user" }.mapNotNull { it.pdf }
            run.call = scope.launch {
                val result = try {
                    AiAnswerer(chat, store.pdfs, search).answer(request, permittedFiles, searchKey, stage = { stage ->
                        dispatchMain {
                            if (runs[id] !== run) return@dispatchMain
                            run.stage = stage
                            run.text = ""
                            run.reasoning = ""
                        }
                    }) { event ->
                        dispatchMain {
                            if (runs[id] !== run) return@dispatchMain
                            if (event is AiStreamEvent.TextDelta) run.text += event.delta
                            if (event is AiStreamEvent.ReasoningDelta) run.reasoning += event.delta
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    dispatchMain {
                        if (runs[id] !== run) return@dispatchMain
                        val failure = e as? AiRequestError
                        finish(id, AiTurn(Uuids.random(), "assistant", run.text, reasoning = run.reasoning,
                            error = humanizeError(failure?.status, failure?.message.orEmpty()), createdAtMs = nowMs()))
                    }
                    return@launch
                }
                dispatchMain {
                    if (runs[id] !== run) return@dispatchMain
                    finish(id, AiTurn(Uuids.random(), "assistant", result.reply.text,
                        reasoning = result.reply.reasoning, usage = result.reply.terminal.usage, createdAtMs = nowMs(),
                        notices = result.notices, sources = result.sources))
                }
            }
            return true
        }

        fun stop() {
            val id = activeSessionId
            val run = runs[id] ?: return
            finish(id, interruptedTurn(run))
            run.call?.cancel()
        }
    }

    private fun interruptedTurn(run: Generation? = null) = AiTurn(
        Uuids.random(), "assistant", run?.text.orEmpty(), reasoning = run?.reasoning.orEmpty(),
        error = "ai_interrupted", createdAtMs = nowMs(),
    )

    private fun finish(id: String, answer: AiTurn) {
        runs.remove(id)
        val current = sessions.firstOrNull { it.id == id } ?: return
        updateSession(current.copy(updatedAtMs = nowMs(), generating = false, turns = current.turns + answer),
            keepInMemory = true)
    }

    private fun updateSession(updated: AiChatSession, keepInMemory: Boolean = false): Boolean =
        persist(history.filterNot { it.id == updated.id } + updated, keepInMemory)

    private fun persist(next: List<AiChatSession>, keepInMemory: Boolean = false): Boolean {
        val ordered = next.sortedByDescending { it.updatedAtMs }
        writeFailed = runCatching { store.saveSessions(ordered) }.isFailure
        if (!writeFailed || keepInMemory) history = ordered
        return !writeFailed
    }
}

/** Full-pane AI workspace shown from the Home sidebar. */
@Composable
internal fun HomeAiPane(
    state: HomeState,
    dark: Boolean,
) {
    val controller = remember(state) { sharedAiController.Chat() }
    val picker = rememberAiPicker()
    val palette = ToolbarPalette.forTheme(dark)
    val hp = LocalHome.current
    var showList by remember { mutableStateOf(false) }
    LaunchedEffect(AppPreferences.trashDays) { controller.account.purgeExpired() }
    DisposableEffect(controller) { onDispose { controller.discardEmptyDraft() } }
    var showSettings by remember { mutableStateOf(false) }
    val opener = LocalOpener.current
    val scope = rememberCoroutineScope()
    fun openSource(chat: AiChatSession) {
        scope.launch {
            val index = documentIndex
            val path = withContext(Dispatchers.Default) { runCatching { index.pathFor(chat.sourceId) }.getOrNull() }
            if (path != null) opener.open(path) else state.say(text("ai_source_lost"))
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(hp.backdrop)) {
        val compact = maxWidth < 640.dp
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(HomeSize.header)
                    .padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s4),
            ) {
                if (compact && !showSettings) AiIconAction(XnotesIcons.sidebar, text("ai_sessions"), palette, showList) {
                    showList = !showList
                }
                BasicText(
                    text(if (showSettings) "ai_settings" else "ai_label"),
                    Modifier.weight(1f).padding(start = Space.s4).semantics { heading() },
                    style = TextStyle(color = hp.text, fontSize = TextSize.heading, fontWeight = FontWeight.SemiBold),
                )
                if (!showSettings) {
                    AiIconAction(XnotesIcons.edit, text("ai_new_chat"), palette) {
                        controller.newSession()
                        showList = false
                    }
                }
                AiIconAction(
                    icon = if (showSettings) XnotesIcons.close else XnotesIcons.sliders,
                    label = text(if (showSettings) "ai_back_to_chat" else "ai_settings"),
                    palette = palette,
                    chosen = showSettings,
                ) { showSettings = !showSettings }
            }
            Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))

            if (showSettings) {
                AiSettingsPane(
                    controller = controller.account,
                    palette = palette,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            } else {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (!compact || showList) AiSessionList(
                        controller = controller,
                        palette = palette,
                        modifier = (if (compact) Modifier.fillMaxWidth() else Modifier.width(240.dp)).fillMaxHeight(),
                        onSelected = { showList = false },
                        openSource = ::openSource,
                    )
                    if (!compact) Box(Modifier.width(MenuSize.hairline).fillMaxHeight().background(palette.border))
                    if (!compact || !showList) AiChatArea(
                        picker = picker, controller = controller,
                        palette = palette,
                        onAttachPage = null,
                        onOpenSettings = { showSettings = true },
                        onCopyNotice = { state.say(text("copied")) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }
    }
}

/** Floating AI overlay shown on top of the active note/PDF/canvas editor. */
@Composable
internal fun EditorAiOverlay(
    editor: InkEditor,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!editor.aiOpen) return
    val controller = editor.aiChat
    val picker = rememberAiPicker()
    val palette = ToolbarPalette.forTheme(dark)
    var showSettings by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(Space.s12)
    val collapsed = editor.aiCollapsed
    Column(
        modifier
            .widthIn(max = 420.dp).fillMaxWidth()
            .then(if (collapsed) Modifier.wrapContentHeight() else Modifier.fillMaxHeight())
            .padding(Space.s12)
            .clip(shape)
            .background(palette.menu)
            .border(MenuSize.hairline, palette.border, shape),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 376.dp
            val tiny = maxWidth < 164.dp
            var more by remember { mutableStateOf(false) }
            fun capture() {
                editor.select(com.xnotes.core.tools.Tool.SCREENSHOT)
                if (editor.tool == com.xnotes.core.tools.Tool.SCREENSHOT) {
                    editor.screenshotSession = controller.activeSessionId
                    editor.aiCollapsed = true
                }
            }
            fun newChat() {
                editor.aiCollapsed = false
                editor.screenshotSession = null
                showHistory = false
                controller.newSession()
                controller.offerDocument(editor)
            }
            fun settings() {
                editor.aiCollapsed = false
                showSettings = !showSettings
            }
            fun history() {
                editor.aiCollapsed = false
                showSettings = false
                showHistory = !showHistory
            }
            val settingsLabel = text(if (showSettings) "ai_back_to_chat" else "ai_settings")
            val collapseLabel = text(if (collapsed) "expand_sidebar" else "collapse_sidebar")
            if (more) AiChoiceDialog(text("more"), palette, { more = false }) {
                if (!editor.effectiveReadOnly) AiSelectListRow(text("screenshot"), false, palette) { more = false; capture() }
                if (!showSettings) AiSelectListRow(text("ai_new_chat"), false, palette) { more = false; newChat() }
                AiSelectListRow(text(if (showHistory) "ai_back_to_chat" else "ai_document_history"), false, palette) { more = false; history() }
                AiSelectListRow(settingsLabel, false, palette) { more = false; settings() }
                if (tiny) AiSelectListRow(collapseLabel, false, palette) { more = false; editor.aiCollapsed = !collapsed }
            }
            Row(
                Modifier.fillMaxWidth().height(HomeSize.header).padding(horizontal = if (tiny) 0.dp else Space.s8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s2),
            ) {
                if (!compact) Image(XnotesIcons.ai, null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(palette.text))
                BasicText(
                    if (showSettings) text("ai_settings") else if (showHistory) text("ai_document_history") else controller.activeSession.title.ifBlank { text("ai_label") },
                    Modifier.weight(1f).semantics { heading() },
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = palette.text, fontSize = TextSize.title, fontWeight = FontWeight.SemiBold),
                )
                if (compact) AiIconAction(XnotesIcons.more, text("more"), palette) { more = true }
                else {
                    if (!showSettings) AiIconAction(XnotesIcons.clock, text("ai_document_history"), palette, chosen = showHistory) { history() }
                    if (!editor.effectiveReadOnly) AiIconAction(XnotesIcons.scissors, text("screenshot"), palette) { capture() }
                    if (!showSettings) AiIconAction(XnotesIcons.edit, text("ai_new_chat"), palette) { newChat() }
                    AiIconAction(XnotesIcons.sliders, settingsLabel, palette, chosen = showSettings) { settings() }
                }
                if (!tiny) AiIconAction(if (collapsed) XnotesIcons.chevronDown else XnotesIcons.chevronUp,
                    collapseLabel, palette) { editor.aiCollapsed = !collapsed }
                AiIconAction(XnotesIcons.close, text("close"), palette) { editor.showAi(false) }
            }
        }
        if (collapsed) return
        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))

        if (showSettings) {
            AiSettingsPane(
                controller = controller.account,
                palette = palette,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else if (showHistory) {
            AiSessionList(
                controller = controller, palette = palette, documentId = editor.session.documentId,
                modifier = Modifier.weight(1f).fillMaxWidth(), onSelected = { showHistory = false },
            )
        } else {
            AiChatArea(
                picker = picker, controller = controller,
                palette = palette,
                onAttachPage = editor.captureCurrentPageForAi?.let { cap ->
                    {
                        val b64 = cap()
                        if (b64 != null) {
                            controller.attach(controller.activeSessionId, AiAttachment(
                                mimeType = "image/png",
                                base64Data = b64,
                                label = text("ai_page_tag"),
                            ))
                        } else editor.notice = text("ai_capture_failed")
                    }
                },
                attachPageLabelKey = if (editor.session.canvas != null) "ai_attach_view" else "ai_attach_page",
                inDocument = true,
                editor = editor,
                onOpenSettings = { showSettings = true },
                onCopyNotice = { editor.notice = text("copied") },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AiSessionList(
    onSelected: () -> Unit,
    controller: AiController.Chat,
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
    documentId: String? = null,
    openSource: ((AiChatSession) -> Unit)? = null,
) {
    var showTrash by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var renaming by remember { mutableStateOf<AiChatSession?>(null) }
    renaming?.let { chat ->
        NameDialog(text("rename"), chat.title, text("save"), null, allowEmpty = false, error = null,
            onConfirm = { controller.account.rename(chat.id, it); renaming = null }, onDismiss = { renaming = null })
    }
    var deleting by remember { mutableStateOf<AiChatSession?>(null) }
    deleting?.let { chat ->
        val permanent = chat.trashedAt != 0L || AppPreferences.trashDays == 0
        val action = text(if (permanent) "delete_permanently" else "move_to_trash")
        com.xnotes.iosapp.home.ConfirmDialog(
            title = action,
            body = fmt(if (permanent) "delete_permanently_body" else "ai_trash_confirm", chat.title),
            confirm = action,
            onConfirm = { controller.account.deleteSession(chat.id, chat.trashedAt); deleting = null },
            onDismiss = { deleting = null },
        )
    }
    val sessions = if (showTrash) controller.account.trash else controller.account.find(query, documentId)
    val now = remember(sessions) { com.xnotes.iosapp.home.nowMillis() }
    LazyColumn(
        modifier.padding(Space.s8),
        verticalArrangement = Arrangement.spacedBy(Space.s4),
    ) {
        if (!showTrash && (documentId == null || query.isNotEmpty() || sessions.isNotEmpty())) item {
            val field = RoundedCornerShape(Space.s8)
            Row(
                Modifier.fillMaxWidth().height(MinTouchTarget).clip(field).background(palette.fill).padding(start = Space.s12),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8),
            ) {
                Image(XnotesIcons.search, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.secondary))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) BasicText(text("ai_search_chats"), style = TextStyle(color = palette.secondary, fontSize = TextSize.body))
                    BasicTextField(query, { query = it }, Modifier.fillMaxWidth().semantics { contentDescription = text("ai_search_chats") }, singleLine = true,
                        textStyle = TextStyle(color = palette.text, fontSize = TextSize.body), cursorBrush = SolidColor(palette.text))
                }
                if (query.isNotEmpty()) AiIconAction(XnotesIcons.close, text("cancel"), palette) { query = "" }
            }
        }
        if (documentId == null && (showTrash || controller.account.trash.isNotEmpty())) item {
            AiCompactPill(text(if (showTrash) "ai_back_to_chat" else "trash"), palette, active = showTrash) {
                showTrash = !showTrash
            }
        }
        if (sessions.isEmpty()) {
            item {
                BasicText(
                    text(if (showTrash) "trash_empty" else if (query.isNotBlank()) "ai_no_matches" else if (documentId != null) "ai_no_document_chats" else "ai_no_sessions"),
                    Modifier.padding(Space.s12),
                    style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                )
            }
        }
        items(sessions, key = { it.id }) { session ->
            val chosen = session.id == controller.activeSessionId
            val shape = RoundedCornerShape(Space.s8)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = MinTouchTarget)
                    .clip(shape)
                    .background(if (chosen) palette.selectionBackground else Color.Transparent)
                    .clickable(enabled = !showTrash, role = Role.Button) { controller.selectSession(session.id); onSelected() }
                    .semantics { selected = chosen }
                    .padding(start = Space.s12, end = Space.s4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val ink = if (chosen) palette.selectionForeground else palette.text
                Column(Modifier.weight(1f).padding(vertical = Space.s6), verticalArrangement = Arrangement.spacedBy(Space.s2)) {
                    BasicText(
                        session.title.ifBlank { text("ai_new_chat") }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = ink, fontSize = TextSize.body, fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal),
                    )
                    BasicText(
                        listOfNotNull(session.sourceName.takeIf { it.isNotEmpty() && documentId == null },
                            com.xnotes.explorer.formatWhen(HomeWords, session.updatedAtMs, now, "relative", false, com.xnotes.iosapp.home.clock24(), kotlinx.datetime.TimeZone.currentSystemDefault())).joinToString(" · "),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = if (chosen) ink.copy(alpha = 0.7f) else palette.secondary, fontSize = TextSize.label),
                    )
                }
                if (showTrash) {
                    AiCompactPill(text("restore"), palette) {
                        controller.restoreSession(session.id)
                        onSelected()
                        showTrash = false
                    }
                }
                var menu by remember { mutableStateOf(false) }
                Box(
                    Modifier.size(MinTouchTarget).clip(RoundedCornerShape(Space.s6))
                        .clickable(role = Role.Button) { if (showTrash) deleting = session else menu = true }
                        .semantics { contentDescription = if (showTrash) text("delete_permanently") else fmt("more_for", session.title) },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(if (showTrash) XnotesIcons.trash else XnotesIcons.more, null, Modifier.size(18.dp),
                        colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.secondary))
                    if (menu) HomeMenu({ menu = false }) {
                        MenuRow(text("rename"), XnotesIcons.edit) { menu = false; renaming = session }
                        if (openSource != null && session.sourceId.isNotEmpty()) {
                            MenuRow(text("ai_open_source"), XnotesIcons.file) { menu = false; openSource(session) }
                        }
                        MenuRow(text(if (AppPreferences.trashDays == 0) "delete_permanently" else "move_to_trash"), XnotesIcons.trash) { menu = false; deleting = session }
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberAiPicker(): FilePicker {
    val picker = remember { FilePicker() }
    DisposableEffect(picker) { onDispose { picker.dispose() } }
    return picker
}

@Composable
private fun AiChatArea(
    picker: FilePicker,
    controller: AiController.Chat,
    palette: ToolbarPalette,
    onAttachPage: (() -> Unit)?,
    attachPageLabelKey: String = "ai_attach_page",
    inDocument: Boolean = false,
    editor: InkEditor? = null,
    onOpenSettings: () -> Unit,
    onCopyNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val provider = controller.chatProvider
    val configured = controller.account.settings.providers.any { it.modelChoices.isNotEmpty() }
    val turns = controller.activeSession.turns
    val listState = rememberLazyListState()
    val draft = controller.draft
    val attachments = controller.attachments
    var attachmentMenu by remember(controller.activeSessionId) { mutableStateOf(false) }
    val ui = LocalUIViewController.current
    val hasPdf = editor?.hasPdf == true
    if (attachmentMenu) {
        AiChoiceDialog(text("ai_attachment"), palette, { attachmentMenu = false }) {
            if (onAttachPage != null) AiSelectListRow(text(attachPageLabelKey), false, palette) {
                attachmentMenu = false
                onAttachPage()
            }
            if (hasPdf && editor != null) AiSelectListRow(text("ai_attach_document"), false, palette) {
                attachmentMenu = false
                controller.attachDocument(editor)
            }
            AiSelectListRow(text("ai_choose_pdf"), false, palette) {
                attachmentMenu = false
                val id = controller.activeSessionId
                val ticket = controller.pdfTicket(id)
                picker.pickPages(ui, pdfOnly = true) { files ->
                    controller.importPdf(id, ticket, files.first()) {
                        files.forEach { runCatching { KFiles.system.delete(it) } }
                    }
                }
            }
        }
    }
    var modelMenuOpen by remember(controller.activeSessionId) { mutableStateOf(false) }

    LaunchedEffect(controller.activeSessionId, turns.size, controller.liveText.length) {
        val total = turns.size + if (controller.streaming) 1 else 0
        if (total > 0) runCatching { listState.scrollToItem(total - 1) }
    }

    if (modelMenuOpen) {
        AiModelQuickPickerDialog(
            controller = controller,
            palette = palette,
            onOpenSettings = {
                modelMenuOpen = false
                onOpenSettings()
            },
            onDismiss = { modelMenuOpen = false },
        )
    }

    Column(modifier) {
        // Messages list
        if (!configured && turns.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(Space.s24), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.s12)) {
                    BasicText(
                        text("ai_empty_title"),
                        style = TextStyle(color = palette.text, fontSize = TextSize.title, fontWeight = FontWeight.Medium),
                    )
                    BasicText(
                        text("ai_empty_hint"),
                        style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                    )
                    AiActionButton(text("ai_configure_provider"), palette, primary = true, onClick = onOpenSettings)
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(Space.s12),
                verticalArrangement = Arrangement.spacedBy(Space.s12),
            ) {
                if (turns.isEmpty() && !controller.streaming) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(vertical = Space.s24), contentAlignment = Alignment.Center) {
                            BasicText(
                                text(if (inDocument) "ai_chat_placeholder_doc" else "ai_chat_placeholder_home"),
                                style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                            )
                        }
                    }
                }
                items(turns, key = { it.id }) { turn ->
                    AiTurnBubble(turn, palette, onCopyNotice,
                        askAgain = if (turn === turns.last() && controller.unanswered != null) ({ controller.askAgain(); Unit }) else null)
                }
                if (controller.streaming) {
                    item(key = "live-streaming") {
                        AiTurnBubble(
                            turn = AiTurn(
                                id = "live",
                                role = "assistant",
                                text = controller.liveText.ifEmpty { text("ai_stage_" + controller.liveStage.name.lowercase()) },
                                reasoning = controller.liveReasoning,
                            ),
                            palette = palette,
                            onCopyNotice = onCopyNotice,
                            isLive = true,
                            waiting = controller.liveText.isEmpty(),
                        )
                    }
                }
            }
        }

        // Error banner
        listOfNotNull(controller.account.historyNotice, controller.liveError).forEach { err ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(palette.fill)
                    .border(MenuSize.hairline, palette.border)
                    .padding(horizontal = Space.s12, vertical = Space.s8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(err, Modifier.weight(1f), style = TextStyle(color = palette.text, fontSize = TextSize.body))
            }
        }

        if (controller.importing || controller.pdf != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.s12), verticalAlignment = Alignment.CenterVertically) {
                val label = if (controller.importing) text("ai_preparing_pdf") else controller.pdf?.let {
                    fmt("ai_pdf_name", it.name, it.pages)
                }.orEmpty()
                BasicText(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = palette.text, fontSize = TextSize.body))
                AiIconAction(XnotesIcons.close, text("ai_remove_pdf"), palette) { controller.removePdf() }
            }
        }
        if (attachments.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Space.s12, vertical = Space.s4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                attachments.forEachIndexed { idx, att ->
                    val thumb = remember(att.base64Data) { decodeAttachmentPreview(att.base64Data) }
                    Row(
                        Modifier
                            .height(MinTouchTarget)
                            .clip(RoundedCornerShape(Space.s8))
                            .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8))
                            .padding(start = Space.s6, end = Space.s4),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s6),
                    ) {
                        if (thumb != null) {
                            Image(
                                bitmap = thumb,
                                contentDescription = att.label.ifBlank { text("ai_screenshot_tag") },
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(32.dp).clip(RoundedCornerShape(Space.s4))
                                    .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s4)),
                            )
                        }
                        BasicText(
                            att.label.ifBlank { text("ai_screenshot_tag") },
                            style = TextStyle(color = palette.text, fontSize = TextSize.label),
                        )
                        Box(
                            Modifier.size(MinTouchTarget).clickable(role = Role.Button) { controller.removeAttachment(idx) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                XnotesIcons.close,
                                contentDescription = text("cancel"),
                                modifier = Modifier.size(14.dp),
                                colorFilter = ColorFilter.tint(palette.secondary),
                            )
                        }
                    }
                }
            }
        }

        if (!configured && turns.isEmpty()) return
        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))

        // Android-style two-part composer card: text input on top, action row (attach / model pill / send) below
        val composerShape = RoundedCornerShape(Space.s12)
        Column(
            Modifier
                .fillMaxWidth()
                .padding(Space.s12)
                .clip(composerShape)
                .border(MenuSize.hairline, palette.border, composerShape)
                .padding(start = Space.s12, end = Space.s8, top = Space.s12, bottom = Space.s4),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 32.dp, max = 140.dp)
                    .padding(end = Space.s4),
                contentAlignment = Alignment.TopStart,
            ) {
                if (draft.isEmpty()) {
                    BasicText(
                        text("ai_input_hint"),
                        style = TextStyle(color = palette.secondary, fontSize = TextSize.bodyLarge),
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { controller.draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge),
                    cursorBrush = SolidColor(palette.text),
                )
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 272.dp
                val modelLabel = if (provider == null) text("ai_choose_model") else listOfNotNull(
                    provider.label.takeIf { controller.account.settings.providers.size > 1 },
                    controller.chatModel,
                    controller.chatEffort.takeIf { it.isNotEmpty() }?.let(::aiEffortLabel),
                ).joinToString(" · ")
                @Composable fun ModelPicker() {
                    AiCompactPill(
                        label = modelLabel,
                        palette = palette,
                        trailing = XnotesIcons.chevronDown,
                        onClick = { modelMenuOpen = true },
                    )
                }
                Column(Modifier.fillMaxWidth()) {
                    if (stacked) ModelPicker()
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s4),
                    ) {
                        AiIconAction(XnotesIcons.paperclip, text("ai_attachment"), palette, enabled = !controller.importing) {
                            attachmentMenu = true
                        }
                        AiIconAction(XnotesIcons.globe, text("ai_web"), palette, chosen = controller.useSearch) {
                            if (!controller.useSearch && !controller.account.hasSearchKey) onOpenSettings()
                            else controller.toggleSearch()
                        }
                        if (!stacked) Box(Modifier.weight(1f)) { ModelPicker() }
                        else Spacer(Modifier.weight(1f))
                        val canSend = !controller.streaming && !controller.importing &&
                            (draft.isNotBlank() || attachments.isNotEmpty() || controller.pdf != null)
                        AiSendCircleButton(
                            busy = controller.streaming,
                            enabled = controller.streaming || canSend,
                            palette = palette,
                        ) {
                            if (controller.streaming) {
                                controller.stop()
                            } else if (provider == null) {
                                modelMenuOpen = true
                            } else {
                                controller.send(draft, attachments)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Android AskAi.kt AiModelChip menu: provider-grouped models, search (>8), settings link, thinking effort bar. */
@Composable
private fun AiModelQuickPickerDialog(
    controller: AiController.Chat,
    palette: ToolbarPalette,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val settings = controller.account.settings
    var query by remember { mutableStateOf("") }
    val groups = remember(settings.providers) {
        settings.providers.filter { it.modelChoices.isNotEmpty() }
    }
    val total = remember(groups) { groups.sumOf { it.modelChoices.size } }
    val needle = query.trim()

    AiChoiceDialog(title = text("ai_model_chip"), palette = palette, onDismiss = onDismiss) {
        if (total > SEARCH_MODELS_AFTER) {
            Box(Modifier.padding(bottom = Space.s8)) {
                val shape = RoundedCornerShape(Space.s8)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(MinTouchTarget)
                        .clip(shape)
                        .background(palette.fill)
                        .border(MenuSize.hairline, palette.border, shape)
                        .padding(horizontal = Space.s12),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s8),
                ) {
                    Image(XnotesIcons.search, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.secondary))
                    Box(Modifier.weight(1f)) {
                        if (query.isEmpty()) BasicText(text("ai_models_filter"), style = TextStyle(color = palette.disabled, fontSize = TextSize.body))
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = TextStyle(color = palette.text, fontSize = TextSize.body),
                            cursorBrush = SolidColor(palette.text),
                        )
                    }
                }
            }
        }
        var shown = 0
        for (p in groups) {
            val matches = p.modelChoices.filter {
                needle.isEmpty() || it.contains(needle, ignoreCase = true) || p.label.contains(needle, ignoreCase = true)
            }
            if (matches.isEmpty()) continue
            shown += matches.size
            BasicText(
                p.label,
                Modifier.padding(horizontal = Space.s12, vertical = Space.s4),
                style = TextStyle(color = palette.secondary, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
            )
            for (m in matches) {
                val active = p.id == controller.chatProvider?.id && m == controller.chatModel
                AiSelectListRow(m, active, palette) {
                    controller.chooseModel(p.id, m)
                    onDismiss()
                }
            }
        }
        if (total > 0 && shown == 0) {
            BasicText(
                text("ai_models_no_match"),
                Modifier.padding(Space.s12),
                style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
            )
        }
        Spacer(Modifier.height(Space.s8))
        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
        Spacer(Modifier.height(Space.s8))
        BasicText(
            text("ai_settings_thinking"),
            Modifier.padding(horizontal = Space.s4, vertical = Space.s4),
            style = TextStyle(color = palette.secondary, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
        )
        val efforts = controller.chatProvider?.availableEfforts(controller.chatModel) ?: listOf("")
        AiSegmentedBar(
            options = efforts.map { it to aiEffortLabel(it) },
            selected = controller.chatEffort,
            palette = palette,
            modifier = Modifier.fillMaxWidth(),
        ) { effort -> controller.chatProvider?.let { controller.chooseModel(it.id, controller.chatModel, effort) } }
        BasicText(
            text("ai_thinking_menu_note"),
            Modifier.padding(horizontal = Space.s4, vertical = Space.s6),
            style = TextStyle(color = palette.secondary, fontSize = TextSize.caption),
        )
        AiActionButton(
            label = text(if (total == 0) "ai_models_set_up" else "ai_models_manage"),
            palette = palette,
            icon = XnotesIcons.sliders,
            modifier = Modifier.fillMaxWidth(),
            onClick = onOpenSettings,
        )
    }
}

/** Round send/stop button matching Android AskAi.kt AiSendButton (36 dp circle inside 48 dp touch target). */
@Composable
private fun AiSendCircleButton(
    busy: Boolean,
    enabled: Boolean,
    palette: ToolbarPalette,
    onClick: () -> Unit,
) {
    val label = text(if (busy) "ai_stop" else "ai_send")
    val fg = if (enabled) palette.selectionForeground else palette.disabled
    Box(
        Modifier
            .size(MinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(if (enabled) palette.selectionBackground else palette.fill),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                if (busy) XnotesIcons.stop else XnotesIcons.arrowUp,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                colorFilter = ColorFilter.tint(fg),
            )
        }
    }
}

@Composable
private fun AiTurnBubble(
    turn: AiTurn,
    palette: ToolbarPalette,
    onCopyNotice: () -> Unit,
    isLive: Boolean = false,
    askAgain: (() -> Unit)? = null,
    waiting: Boolean = false,
) {
    val isUser = turn.role == "user"
    var showReasoning by remember(turn.id) { mutableStateOf(isLive) }
    val shape = RoundedCornerShape(Space.s12)

    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .clip(shape)
                .background(if (isUser) palette.selectionBackground else palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s12),
            verticalArrangement = Arrangement.spacedBy(Space.s6),
        ) {
            turn.pdf?.let { file ->
                BasicText(fmt("ai_pdf_name", file.name, file.pages),
                    style = TextStyle(color = palette.selectionForeground, fontSize = TextSize.label))
            }
            if (isUser && turn.imageCount > 0) {
                BasicText(
                    if (turn.imageCount == 1) text("ai_images_attached_one") else fmt("ai_images_attached", turn.imageCount),
                    style = TextStyle(color = palette.selectionForeground, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
                )
            }
            if (!isUser && turn.reasoning.isNotBlank()) {
                AiCompactPill(
                    label = text(if (showReasoning) "ai_hide_thinking" else "ai_show_thinking"),
                    palette = palette,
                    trailing = if (showReasoning) XnotesIcons.chevronUp else XnotesIcons.chevronDown,
                ) { showReasoning = !showReasoning }
                if (showReasoning) {
                    BasicText(
                        turn.reasoning,
                        Modifier
                            .fillMaxWidth()
                            .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8))
                            .padding(Space.s8),
                        style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                    )
                }
            }
            if (turn.text.isNotEmpty() && !isUser && !waiting) AiMarkdownText(turn.text, palette, onCopyNotice)
            else if (turn.text.isNotEmpty()) {
                BasicText(
                    turn.text,
                    style = TextStyle(
                        color = if (isUser) palette.selectionForeground else palette.secondary,
                        fontSize = TextSize.bodyLarge,
                    ),
                )
            }
            if (!isUser && turn.error != null) {
                BasicText(
                    if (turn.error == "ai_interrupted") text("ai_interrupted") else turn.error.orEmpty(),
                    style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                )
            }
            if (!isUser && !isLive) {
                for (notice in turn.notices) {
                    BasicText(text("ai_note_" + notice.name.lowercase()),
                        style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                }
                if (turn.sources.isNotEmpty()) {
                    var sourcesOpen by remember(turn.id) { mutableStateOf(false) }
                    AiCompactPill(fmt("ai_sources", turn.sources.size), palette, active = sourcesOpen) { sourcesOpen = !sourcesOpen }
                    if (sourcesOpen) for (source in turn.sources) {
                        BasicText(source, Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).clickable {
                            UIPasteboard.generalPasteboard.string = source
                            onCopyNotice()
                        }.padding(vertical = Space.s8), style = TextStyle(color = palette.text, fontSize = TextSize.label))
                    }
                }
                val usage = turn.usage
                if (usage?.truncated == true) {
                    BasicText(
                        text("ai_truncated_notice"),
                        style = TextStyle(color = palette.text, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s8),
                ) {
                    if (usage != null && (usage.inputTokens != null || usage.outputTokens != null)) {
                        val parts = buildList {
                            usage.inputTokens?.let { add(fmt("ai_tokens_in", it)) }
                            usage.outputTokens?.let { add(fmt("ai_tokens_out", it)) }
                        }
                        BasicText(
                            parts.joinToString(" · "),
                            Modifier.weight(1f),
                            style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (askAgain != null) AiCompactPill(text("ai_ask_again"), palette, leading = XnotesIcons.restore, onClick = askAgain)
                    if (turn.text.isNotBlank()) {
                        AiCompactPill(
                            label = text("selection_copy"),
                            palette = palette,
                            leading = XnotesIcons.copy,
                        ) {
                            UIPasteboard.generalPasteboard.string = turn.text
                            onCopyNotice()
                        }
                    }
                }
            }
        }
    }
}

/** Uniform 48 dp icon button matching Android AskAi.kt AiIconButton (48 dp target, 20 dp icon). */
@Composable
internal fun AiIconAction(
    icon: ImageVector,
    label: String,
    palette: ToolbarPalette,
    chosen: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier
            .size(MinTouchTarget)
            .clip(shape)
            .background(if (chosen) palette.selectionBackground else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            colorFilter = ColorFilter.tint(
                when {
                    !enabled -> palette.disabled
                    chosen -> palette.selectionForeground
                    else -> palette.text
                },
            ),
        )
    }
}
