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
import com.xnotes.iosapp.home.HomeState
import com.xnotes.iosapp.home.LocalHome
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
        store = IosAiStore(KFiles.system, IosStorageLocations.`private` / "ai"),
        client = IosAiClient(),
    )
}

internal class AiController(
    val store: IosAiStore,
    private val client: IosAiClient = IosAiClient(),
    private val dispatchMain: (() -> Unit) -> Unit = { block -> NSOperationQueue.mainQueue.addOperationWithBlock(block) },
) {
    var settings by mutableStateOf(store.loadSettings()); private set
    var sessions by mutableStateOf(store.loadSessions()); private set
    var activeSessionId by mutableStateOf<String?>(sessions.firstOrNull()?.id); private set
    var streaming by mutableStateOf(false); private set
    var liveText by mutableStateOf(""); private set
    var liveReasoning by mutableStateOf(""); private set
    var liveError by mutableStateOf<String?>(null); private set
    var testing by mutableStateOf(false); private set
    var testMessage by mutableStateOf<String?>(null); private set

    private var activeCall: AiCallHandle? = null
    private var testCall: AiCallHandle? = null

    val activeSession: AiChatSession?
        get() = sessions.firstOrNull { it.id == activeSessionId }

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

    fun keyFor(providerId: String): String = store.keys.get(providerId).orEmpty()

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
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isNotEmpty()) {
            store.keys.set(normalized.id, trimmedKey)
        } else if (clearKeyWhenBlank) {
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
        stop()
        store.clearAll()
        settings = store.loadSettings()
        testMessage = null
        liveError = null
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
        val key = apiKey.ifBlank { keyFor(config.id) }
        return client.fetchModels(config, key) { result ->
            dispatchMain { onResult(result) }
        }
    }

    fun testConnection(config: AiProviderConfig, apiKey: String) {
        testCall?.cancel()
        val key = apiKey.ifBlank { keyFor(config.id) }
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

    fun newSession(): AiChatSession {
        stop()
        val now = nowMs()
        val created = AiChatSession(
            id = Uuids.random(),
            title = text("ai_new_chat"),
            createdAtMs = now,
            updatedAtMs = now,
            turns = emptyList(),
        )
        sessions = listOf(created) + sessions
        activeSessionId = created.id
        liveError = null
        store.saveSessions(sessions)
        return created
    }

    fun selectSession(id: String) {
        if (streaming) stop()
        activeSessionId = id
        liveError = null
    }

    fun deleteSession(id: String) {
        if (activeSessionId == id && streaming) stop()
        sessions = sessions.filterNot { it.id == id }
        if (activeSessionId == id) activeSessionId = sessions.firstOrNull()?.id
        store.saveSessions(sessions)
    }

    fun clearActiveSession() {
        val current = activeSession ?: return
        if (streaming) stop()
        updateSession(current.copy(turns = emptyList(), updatedAtMs = nowMs()))
        liveError = null
    }

    fun send(prompt: String, attachments: List<AiAttachment> = emptyList()): Boolean {
        if (streaming) return false
        val trimmed = prompt.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return false
        val provider = settings.activeProvider() ?: run {
            liveError = text("ai_need_provider")
            return false
        }
        val model = settings.resolvedModel().ifBlank { provider.models.firstOrNull().orEmpty() }
        if (model.isBlank()) {
            liveError = text("ai_need_model")
            return false
        }
        val apiKey = keyFor(provider.id)
        if (apiKey.isBlank()) {
            liveError = text("ai_need_key")
            return false
        }

        val session = activeSession ?: newSession()
        val now = nowMs()
        val userTurn = AiTurn(
            id = Uuids.random(),
            role = "user",
            text = trimmed,
            imageCount = attachments.size,
            createdAtMs = now,
        )
        val autoTitle = if (session.turns.isEmpty() && trimmed.isNotEmpty()) {
            trimmed.replace('\n', ' ').take(28)
        } else session.title
        val updated = session.copy(
            title = autoTitle,
            updatedAtMs = now,
            turns = session.turns + userTurn,
        )
        updateSession(updated)

        val requestMessages = buildList {
            for (turn in session.turns) {
                if (turn.error == null && (turn.text.isNotEmpty() || turn.role == "user")) {
                    add(AiRequestMessage(role = turn.role, text = turn.text))
                }
            }
            add(AiRequestMessage(role = "user", text = trimmed, attachments = attachments))
        }

        streaming = true
        liveText = ""
        liveReasoning = ""
        liveError = null

        val targetSessionId = updated.id
        val effectiveMaxTokens = settings.maxTokens.takeIf { it > 0 } ?: provider.maxTokens
        activeCall = client.stream(
            provider = provider,
            apiKey = apiKey,
            model = model,
            systemPrompt = settings.systemPrompt,
            messages = requestMessages,
            thinkingEffort = settings.thinkingEffort,
            maxTokens = effectiveMaxTokens,
        ) { event ->
            dispatchMain {
                when (event) {
                    is AiStreamEvent.TextDelta -> liveText += event.delta
                    is AiStreamEvent.ReasoningDelta -> liveReasoning += event.delta
                    is AiStreamEvent.Done -> {
                        val finalText = liveText
                        val finalReasoning = liveReasoning
                        streaming = false
                        activeCall = null
                        liveText = ""
                        liveReasoning = ""
                        appendAssistantTurn(
                            sessionId = targetSessionId,
                            text = finalText,
                            reasoning = finalReasoning,
                            usage = event.usage,
                            error = null,
                        )
                    }
                    is AiStreamEvent.Failed -> {
                        val partialText = liveText
                        val partialReasoning = liveReasoning
                        val friendly = humanizeError(event.httpStatus, event.message)
                        streaming = false
                        activeCall = null
                        liveText = ""
                        liveReasoning = ""
                        liveError = friendly
                        appendAssistantTurn(
                            sessionId = targetSessionId,
                            text = partialText,
                            reasoning = partialReasoning,
                            usage = null,
                            error = friendly,
                        )
                    }
                }
            }
        }
        return true
    }

    fun stop() {
        if (!streaming) return
        val call = activeCall
        activeCall = null
        call?.cancel()
        val partialText = liveText
        val partialReasoning = liveReasoning
        streaming = false
        liveText = ""
        liveReasoning = ""
        val sid = activeSessionId
        if (sid != null && (partialText.isNotBlank() || partialReasoning.isNotBlank())) {
            appendAssistantTurn(sid, partialText, partialReasoning, usage = null, error = null)
        }
    }

    private fun appendAssistantTurn(
        sessionId: String,
        text: String,
        reasoning: String,
        usage: AiUsage?,
        error: String?,
    ) {
        val current = sessions.firstOrNull { it.id == sessionId } ?: return
        val turn = AiTurn(
            id = Uuids.random(),
            role = "assistant",
            text = text,
            reasoning = reasoning,
            usage = usage,
            error = error,
            createdAtMs = nowMs(),
        )
        updateSession(current.copy(updatedAtMs = nowMs(), turns = current.turns + turn))
    }

    private fun updateSession(updated: AiChatSession) {
        val idx = sessions.indexOfFirst { it.id == updated.id }
        val next = if (idx >= 0) {
            sessions.toMutableList().apply { this[idx] = updated }
        } else {
            listOf(updated) + sessions
        }
        sessions = next.sortedByDescending { it.updatedAtMs }
        store.saveSessions(sessions)
    }
}

/** Full-pane AI workspace shown from the Home sidebar. */
@Composable
internal fun HomeAiPane(
    state: HomeState,
    dark: Boolean,
    controller: AiController = sharedAiController,
) {
    val palette = ToolbarPalette.forTheme(dark)
    val hp = LocalHome.current
    var showSettings by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(hp.backdrop)) {
        // Uniform 56 dp header bar matching Android AskAi
        Row(
            Modifier
                .fillMaxWidth()
                .height(HomeSize.header)
                .padding(horizontal = Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s4),
        ) {
            BasicText(
                text(if (showSettings) "ai_settings" else "ai_label"),
                Modifier.weight(1f).padding(start = Space.s4).semantics { heading() },
                style = TextStyle(color = hp.text, fontSize = TextSize.heading, fontWeight = FontWeight.SemiBold),
            )
            if (!showSettings) {
                AiIconAction(XnotesIcons.edit, text("ai_new_chat"), palette) {
                    controller.newSession()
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
                controller = controller,
                palette = palette,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                AiSessionList(
                    controller = controller,
                    palette = palette,
                    modifier = Modifier.width(240.dp).fillMaxHeight(),
                )
                Box(Modifier.width(MenuSize.hairline).fillMaxHeight().background(palette.border))
                AiChatArea(
                    controller = controller,
                    palette = palette,
                    attachments = emptyList(),
                    onRemoveAttachment = {},
                    onAttachPage = null,
                    onOpenSettings = { showSettings = true },
                    onCopyNotice = { state.say(text("copied")) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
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
    controller: AiController = sharedAiController,
) {
    if (!editor.aiOpen) return
    val palette = ToolbarPalette.forTheme(dark)
    var showSettings by remember { mutableStateOf(false) }
    var attachments by remember { mutableStateOf(emptyList<AiAttachment>()) }

    LaunchedEffect(editor.pendingAiAttachment) {
        val pending = editor.pendingAiAttachment ?: return@LaunchedEffect
        editor.pendingAiAttachment = null
        attachments = attachments + AiAttachment(
            mimeType = pending.first,
            base64Data = pending.second,
            label = text("ai_screenshot_tag"),
        )
    }

    val shape = RoundedCornerShape(Space.s12)
    val collapsed = editor.aiCollapsed
    Column(
        modifier
            .width(420.dp)
            .then(if (collapsed) Modifier.wrapContentHeight() else Modifier.fillMaxHeight())
            .padding(Space.s12)
            .clip(shape)
            .background(palette.menu)
            .border(MenuSize.hairline, palette.border, shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(HomeSize.header)
                .padding(horizontal = Space.s8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s2),
        ) {
            Spacer(Modifier.width(Space.s4))
            Image(
                XnotesIcons.ai,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                colorFilter = ColorFilter.tint(palette.text),
            )
            Spacer(Modifier.width(Space.s4))
            BasicText(
                if (showSettings) text("ai_settings") else controller.activeSession?.title?.ifBlank { text("ai_label") } ?: text("ai_label"),
                Modifier.weight(1f).semantics { heading() },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = palette.text, fontSize = TextSize.title, fontWeight = FontWeight.SemiBold),
            )
            if (!editor.effectiveReadOnly) {
                AiIconAction(XnotesIcons.scissors, text("screenshot"), palette) {
                    editor.aiCollapsed = true
                    editor.aiAwaitingScreenshot = true
                    editor.select(com.xnotes.core.tools.Tool.SCREENSHOT)
                }
            }
            if (!showSettings) {
                AiIconAction(XnotesIcons.edit, text("ai_new_chat"), palette) {
                    editor.aiCollapsed = false
                    controller.newSession()
                }
            }
            AiIconAction(
                XnotesIcons.sliders,
                text(if (showSettings) "ai_back_to_chat" else "ai_settings"),
                palette,
                chosen = showSettings,
            ) {
                editor.aiCollapsed = false
                showSettings = !showSettings
            }
            AiIconAction(
                if (collapsed) XnotesIcons.chevronDown else XnotesIcons.chevronUp,
                text(if (collapsed) "expand_sidebar" else "collapse_sidebar"),
                palette,
            ) { editor.aiCollapsed = !collapsed }
            AiIconAction(XnotesIcons.close, text("close"), palette) {
                editor.aiOpen = false
                editor.aiCollapsed = false
                editor.aiAwaitingScreenshot = false
            }
        }
        if (collapsed) return
        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))

        if (showSettings) {
            AiSettingsPane(
                controller = controller,
                palette = palette,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            AiChatArea(
                controller = controller,
                palette = palette,
                attachments = attachments,
                onRemoveAttachment = { idx -> attachments = attachments.filterIndexed { i, _ -> i != idx } },
                onAttachPage = editor.captureCurrentPageForAi?.let { cap ->
                    {
                        val b64 = cap()
                        if (b64 != null) {
                            attachments = attachments + AiAttachment(
                                mimeType = "image/png",
                                base64Data = b64,
                                label = text("ai_page_tag"),
                            )
                        }
                    }
                },
                attachPageLabelKey = if (editor.session.canvas != null) "ai_attach_view" else "ai_attach_page",
                inDocument = true,
                onSentClearAttachments = { attachments = emptyList() },
                onOpenSettings = { showSettings = true },
                onCopyNotice = { editor.notice = text("copied") },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AiSessionList(
    controller: AiController,
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
) {
    val sessions = controller.sessions
    LazyColumn(
        modifier.padding(Space.s8),
        verticalArrangement = Arrangement.spacedBy(Space.s4),
    ) {
        if (sessions.isEmpty()) {
            item {
                BasicText(
                    text("ai_no_sessions"),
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
                    .clickable(role = Role.Button) { controller.selectSession(session.id) }
                    .semantics { selected = chosen }
                    .padding(start = Space.s12, end = Space.s4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    session.title.ifBlank { text("ai_new_chat") },
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = if (chosen) palette.selectionForeground else palette.text,
                        fontSize = TextSize.body,
                        fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal,
                    ),
                )
                Box(
                    Modifier
                        .size(MinTouchTarget)
                        .clip(RoundedCornerShape(Space.s6))
                        .clickable(role = Role.Button) { controller.deleteSession(session.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        XnotesIcons.trash,
                        contentDescription = text("selection_delete"),
                        modifier = Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.secondary),
                    )
                }
            }
        }
    }
}

@Composable
private fun AiChatArea(
    controller: AiController,
    palette: ToolbarPalette,
    attachments: List<AiAttachment>,
    onRemoveAttachment: (Int) -> Unit,
    onAttachPage: (() -> Unit)?,
    attachPageLabelKey: String = "ai_attach_page",
    inDocument: Boolean = false,
    onSentClearAttachments: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onCopyNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val provider = controller.settings.activeProvider()
    val turns = controller.activeSession?.turns.orEmpty()
    val listState = rememberLazyListState()
    var draft by remember { mutableStateOf("") }
    var modelMenuOpen by remember { mutableStateOf(false) }

    LaunchedEffect(turns.size, controller.liveText.length) {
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
        if (provider == null) {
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
                    AiTurnBubble(turn, palette, onCopyNotice)
                }
                if (controller.streaming) {
                    item(key = "live-streaming") {
                        AiTurnBubble(
                            turn = AiTurn(
                                id = "live",
                                role = "assistant",
                                text = controller.liveText.ifEmpty { text("ai_thinking_now") },
                                reasoning = controller.liveReasoning,
                            ),
                            palette = palette,
                            onCopyNotice = onCopyNotice,
                            isLive = true,
                        )
                    }
                }
            }
        }

        // Error banner
        controller.liveError?.let { err ->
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

        // Pending image attachments row
        if (provider != null && attachments.isNotEmpty()) {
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
                            Modifier.size(32.dp).clickable(role = Role.Button) { onRemoveAttachment(idx) },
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

        if (provider == null) return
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
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge),
                    cursorBrush = SolidColor(palette.text),
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s4),
            ) {
                if (onAttachPage != null) {
                    AiCompactPill(
                        label = text(attachPageLabelKey),
                        palette = palette,
                        leading = XnotesIcons.paperclip,
                        onClick = onAttachPage,
                    )
                }
                val modelLabel = remember(controller.settings) {
                    val s = controller.settings
                    val p = s.activeProvider()
                    val m = s.resolvedModel().ifBlank { text("ai_settings_no_model") }
                    listOfNotNull(
                        p?.label?.takeIf { s.providers.size > 1 },
                        m,
                        s.thinkingEffort.takeIf { it.isNotEmpty() }?.let(::aiEffortLabel),
                    ).joinToString(" · ")
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    AiCompactPill(
                        label = modelLabel,
                        palette = palette,
                        trailing = XnotesIcons.chevronDown,
                        onClick = { modelMenuOpen = true },
                    )
                }
                val canSend = !controller.streaming && (draft.isNotBlank() || attachments.isNotEmpty())
                AiSendCircleButton(
                    busy = controller.streaming,
                    enabled = controller.streaming || canSend,
                    palette = palette,
                ) {
                    if (controller.streaming) {
                        controller.stop()
                    } else if (controller.send(draft, attachments)) {
                        draft = ""
                        onSentClearAttachments()
                    }
                }
            }
        }
    }
}

/** Android AskAi.kt AiModelChip menu: provider-grouped models, search (>8), settings link, thinking effort bar. */
@Composable
private fun AiModelQuickPickerDialog(
    controller: AiController,
    palette: ToolbarPalette,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val settings = controller.settings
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
                val active = p.id == settings.activeProviderId && m == settings.resolvedModel()
                AiSelectListRow(m, active, palette) {
                    controller.selectProvider(p.id, m)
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
        val efforts = settings.availableEfforts()
        AiSegmentedBar(
            options = efforts.map { it to aiEffortLabel(it) },
            selected = settings.thinkingEffort,
            palette = palette,
            modifier = Modifier.fillMaxWidth(),
        ) { controller.setThinkingEffort(it) }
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
            if (turn.text.isNotEmpty()) {
                BasicText(
                    turn.text,
                    style = TextStyle(
                        color = if (isUser) palette.selectionForeground else palette.text,
                        fontSize = TextSize.bodyLarge,
                    ),
                )
            }
            if (!isUser && turn.error != null) {
                BasicText(
                    turn.error.orEmpty(),
                    style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                )
            }
            if (!isUser && !isLive) {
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
