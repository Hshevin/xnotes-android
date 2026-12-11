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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
import platform.Foundation.NSData
import platform.Foundation.NSDataBase64DecodingIgnoreUnknownCharacters
import platform.Foundation.NSDate
import platform.Foundation.NSOperationQueue
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIPasteboard
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret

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

    fun saveProvider(config: AiProviderConfig, apiKey: String) {
        val cleanModels = config.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val resolvedDefault = config.defaultModel.trim().ifBlank { cleanModels.firstOrNull().orEmpty() }
        val normalized = config.copy(
            name = config.name.trim().ifBlank { config.protocol.id },
            baseUrl = config.baseUrl.trim(),
            models = if (resolvedDefault.isNotEmpty() && resolvedDefault !in cleanModels) listOf(resolvedDefault) + cleanModels else cleanModels,
            defaultModel = resolvedDefault,
        )
        if (apiKey.isNotEmpty()) {
            store.keys.set(normalized.id, apiKey)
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
        )
        store.saveSettings(settings)
    }

    fun deleteProvider(providerId: String) {
        store.deleteProvider(providerId)
        settings = store.loadSettings()
    }

    fun selectProvider(providerId: String, model: String? = null) {
        val target = settings.providers.firstOrNull { it.id == providerId } ?: return
        val resolvedModel = model?.takeIf { it.isNotBlank() } ?: target.defaultModel
        settings = settings.copy(activeProviderId = target.id, activeModel = resolvedModel)
        store.saveSettings(settings)
    }

    fun setThinkingEffort(effort: String) {
        settings = settings.copy(thinkingEffort = effort)
        store.saveSettings(settings)
    }

    fun clearTestMessage() {
        testMessage = null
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
        activeCall = client.stream(
            provider = provider,
            apiKey = apiKey,
            model = model,
            systemPrompt = settings.systemPrompt,
            messages = requestMessages,
            thinkingEffort = settings.thinkingEffort,
            maxTokens = provider.maxTokens,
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
                        streaming = false
                        activeCall = null
                        liveText = ""
                        liveReasoning = ""
                        liveError = event.message
                        appendAssistantTurn(
                            sessionId = targetSessionId,
                            text = partialText,
                            reasoning = partialReasoning,
                            usage = null,
                            error = event.message,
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
    var showProviders by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(hp.backdrop)) {
        // Header bar
        Row(
            Modifier
                .fillMaxWidth()
                .height(HomeSize.header)
                .padding(horizontal = Space.s16),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            BasicText(
                text("ai_label"),
                Modifier.weight(1f).semantics { heading() },
                style = TextStyle(color = hp.text, fontSize = TextSize.heading, fontWeight = FontWeight.SemiBold),
            )
            AiHeaderChip(
                label = text(if (showProviders) "ai_back_to_chat" else "ai_providers"),
                chosen = showProviders,
                palette = palette,
            ) { showProviders = !showProviders }
            if (!showProviders) {
                AiHeaderChip(label = text("ai_new_chat"), chosen = false, palette = palette) {
                    controller.newSession()
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))

        if (showProviders) {
            AiProvidersView(
                controller = controller,
                palette = palette,
                onDone = { showProviders = false },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                // Session list sidebar
                AiSessionList(
                    controller = controller,
                    palette = palette,
                    modifier = Modifier.width(220.dp).fillMaxHeight(),
                )
                Box(Modifier.width(MenuSize.hairline).fillMaxHeight().background(palette.border))
                // Chat workspace
                AiChatArea(
                    controller = controller,
                    palette = palette,
                    attachments = emptyList(),
                    onRemoveAttachment = {},
                    onAttachPage = null,
                    onOpenProviders = { showProviders = true },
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
    var showProviders by remember { mutableStateOf(false) }
    var attachments by remember { mutableStateOf(emptyList<AiAttachment>()) }

    // Adopt screenshot attachments handed over by the Screenshot tool.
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
                .heightIn(min = MinTouchTarget)
                .padding(horizontal = Space.s8, vertical = Space.s4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s2),
        ) {
            Spacer(Modifier.width(Space.s4))
            Image(
                XnotesIcons.ai,
                contentDescription = null,
                modifier = Modifier.size(ToolbarSize.icon),
                colorFilter = ColorFilter.tint(palette.text),
            )
            Spacer(Modifier.width(Space.s4))
            BasicText(
                controller.activeSession?.title?.ifBlank { text("ai_label") } ?: text("ai_label"),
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
            if (!showProviders) {
                AiIconAction(XnotesIcons.edit, text("ai_new_chat"), palette) {
                    editor.aiCollapsed = false
                    controller.newSession()
                }
            }
            AiIconAction(
                XnotesIcons.sliders,
                text(if (showProviders) "ai_back_to_chat" else "ai_providers"),
                palette,
                chosen = showProviders,
            ) {
                editor.aiCollapsed = false
                showProviders = !showProviders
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

        if (showProviders) {
            AiProvidersView(
                controller = controller,
                palette = palette,
                onDone = { showProviders = false },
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
                onOpenProviders = { showProviders = true },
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
                    .padding(horizontal = Space.s12, vertical = Space.s6),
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
    onOpenProviders: () -> Unit,
    onCopyNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val provider = controller.settings.activeProvider()
    val resolvedModel = controller.settings.resolvedModel()
    val turns = controller.activeSession?.turns.orEmpty()
    val listState = rememberLazyListState()
    var draft by remember { mutableStateOf("") }

    LaunchedEffect(turns.size, controller.liveText.length) {
        val total = turns.size + if (controller.streaming) 1 else 0
        if (total > 0) runCatching { listState.scrollToItem(total - 1) }
    }

    Column(modifier) {
        // Model & thinking bar
        if (provider != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Space.s12, vertical = Space.s8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                // Provider cycle / selector chips
                for (p in controller.settings.providers) {
                    val active = p.id == provider.id
                    AiHeaderChip(p.name, active, palette) { controller.selectProvider(p.id) }
                }
                if (provider.models.size > 1) {
                    Box(Modifier.width(MenuSize.hairline).height(20.dp).background(palette.border))
                    for (m in provider.models) {
                        AiHeaderChip(m, m == resolvedModel, palette) { controller.selectProvider(provider.id, m) }
                    }
                }
                Box(Modifier.width(MenuSize.hairline).height(20.dp).background(palette.border))
                BasicText(
                    text("ai_thinking_label"),
                    style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
                )
                val efforts = listOf("" to "ai_effort_default", "off" to "ai_effort_off", "low" to "ai_effort_low", "medium" to "ai_effort_medium", "high" to "ai_effort_high")
                for ((effort, key) in efforts) {
                    AiHeaderChip(text(key), controller.settings.thinkingEffort == effort, palette) {
                        controller.setThinkingEffort(effort)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
        }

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
                    AiPrimaryButton(text("ai_configure_provider"), palette, onClick = onOpenProviders)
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

        // Attachment chips + attach-page button (only when a provider is configured)
        if (provider != null && (attachments.isNotEmpty() || onAttachPage != null)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Space.s12, vertical = Space.s4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                if (onAttachPage != null) {
                    AiHeaderChip(text(attachPageLabelKey), false, palette, onClick = onAttachPage)
                }
                attachments.forEachIndexed { idx, att ->
                    val thumb = remember(att.base64Data) { decodeAttachmentPreview(att.base64Data) }
                    Row(
                        Modifier
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(Space.s8))
                            .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8))
                            .padding(horizontal = Space.s6, vertical = Space.s4),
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
                        Image(
                            XnotesIcons.close,
                            contentDescription = text("cancel"),
                            modifier = Modifier.size(14.dp).clickable(role = Role.Button) { onRemoveAttachment(idx) },
                            colorFilter = ColorFilter.tint(palette.secondary),
                        )
                    }
                }
            }
        }

        if (provider == null) return
        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))

        // Composer row
        Row(
            Modifier
                .fillMaxWidth()
                .padding(Space.s12),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            val fieldShape = RoundedCornerShape(Space.s12)
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = MinTouchTarget, max = 140.dp)
                    .clip(fieldShape)
                    .border(MenuSize.hairline, palette.border, fieldShape)
                    .padding(horizontal = Space.s12, vertical = Space.s12),
                contentAlignment = Alignment.CenterStart,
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
            val canSend = !controller.streaming && (draft.isNotBlank() || attachments.isNotEmpty())
            val actionShape = RoundedCornerShape(Space.s12)
            Box(
                Modifier
                    .size(MinTouchTarget)
                    .clip(actionShape)
                    .background(if (controller.streaming || canSend) palette.selectionBackground else Color.Transparent)
                    .border(MenuSize.hairline, palette.border, actionShape)
                    .clickable(enabled = controller.streaming || canSend, role = Role.Button) {
                        if (controller.streaming) {
                            controller.stop()
                        } else if (controller.send(draft, attachments)) {
                            draft = ""
                            onSentClearAttachments()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    if (controller.streaming) XnotesIcons.stop else XnotesIcons.arrowUp,
                    contentDescription = text(if (controller.streaming) "ai_stop" else "ai_send"),
                    modifier = Modifier.size(ToolbarSize.icon),
                    colorFilter = ColorFilter.tint(
                        if (controller.streaming || canSend) palette.selectionForeground else palette.disabled,
                    ),
                )
            }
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
                Row(
                    Modifier
                        .clip(RoundedCornerShape(Space.s6))
                        .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s6))
                        .clickable(role = Role.Button) { showReasoning = !showReasoning }
                        .padding(horizontal = Space.s8, vertical = Space.s4),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s4),
                ) {
                    BasicText(
                        text(if (showReasoning) "ai_hide_thinking" else "ai_show_thinking"),
                        style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
                    )
                }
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
                        Row(
                            Modifier
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(Space.s6))
                                .clickable(role = Role.Button) {
                                    UIPasteboard.generalPasteboard.string = turn.text
                                    onCopyNotice()
                                }
                                .padding(horizontal = Space.s8),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.s4),
                        ) {
                            Image(
                                XnotesIcons.copy,
                                contentDescription = text("selection_copy"),
                                modifier = Modifier.size(16.dp),
                                colorFilter = ColorFilter.tint(palette.secondary),
                            )
                            BasicText(
                                text("selection_copy"),
                                style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiProvidersView(
    controller: AiController,
    palette: ToolbarPalette,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var editingId by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf(AiApiProtocol.OPENAI_CHAT) }
    var baseUrl by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var modelsText by remember { mutableStateOf("") }
    var thinkingFormat by remember { mutableStateOf("auto") }
    var showKey by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }

    fun loadForEdit(p: AiProviderConfig, isPreset: Boolean = false) {
        editingId = if (isPreset) Uuids.random() else p.id
        name = p.name
        protocol = p.protocol
        baseUrl = p.baseUrl
        apiKey = if (isPreset) "" else controller.keyFor(p.id)
        modelsText = p.models.joinToString(", ")
        thinkingFormat = p.thinkingFormat
        formError = null
        controller.clearTestMessage()
    }

    fun buildCandidate(): AiProviderConfig {
        val models = modelsText.split(',', '，', '、', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return AiProviderConfig(
            id = editingId ?: Uuids.random(),
            name = name.trim().ifBlank { text("ai_custom_provider") },
            protocol = protocol,
            baseUrl = baseUrl.trim(),
            models = models,
            defaultModel = models.firstOrNull().orEmpty(),
            thinkingFormat = thinkingFormat,
        )
    }

    Column(
        modifier
            .verticalScroll(rememberScrollState())
            .padding(Space.s16),
        verticalArrangement = Arrangement.spacedBy(Space.s16),
    ) {
        // Configured providers
        if (controller.settings.providers.isNotEmpty()) {
            BasicText(
                text("ai_saved_providers"),
                style = TextStyle(color = palette.text, fontSize = TextSize.title, fontWeight = FontWeight.Medium),
            )
            Column(verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                for (p in controller.settings.providers) {
                    val active = p.id == controller.settings.activeProvider()?.id
                    val shape = RoundedCornerShape(Space.s12)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .border(MenuSize.hairline, if (active) palette.text else palette.border, shape)
                            .padding(Space.s12),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        Column(Modifier.weight(1f)) {
                            BasicText(p.name, style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium))
                            BasicText(
                                "${p.defaultModel} · ${p.baseUrl}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
                            )
                        }
                        AiHeaderChip(text(if (active) "ai_active" else "ai_use"), active, palette) {
                            controller.selectProvider(p.id)
                        }
                        AiHeaderChip(text("ai_edit"), false, palette) { loadForEdit(p) }
                        AiHeaderChip(text("selection_delete"), false, palette) {
                            controller.deleteProvider(p.id)
                            if (editingId == p.id) editingId = null
                        }
                    }
                }
            }
        }

        // Presets row
        BasicText(
            text("ai_add_preset"),
            style = TextStyle(color = palette.text, fontSize = TextSize.title, fontWeight = FontWeight.Medium),
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            for (preset in AiProviderPresets.presets()) {
                AiHeaderChip(preset.name, false, palette) { loadForEdit(preset, isPreset = true) }
            }
            AiHeaderChip(text("ai_custom_provider"), false, palette) {
                editingId = Uuids.random()
                name = ""
                protocol = AiApiProtocol.OPENAI_CHAT
                baseUrl = "https://"
                apiKey = ""
                modelsText = ""
                thinkingFormat = "auto"
                formError = null
                controller.clearTestMessage()
            }
        }

        // Provider form
        if (editingId != null) {
            val formShape = RoundedCornerShape(Space.s12)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(formShape)
                    .border(MenuSize.hairline, palette.border, formShape)
                    .padding(Space.s16),
                verticalArrangement = Arrangement.spacedBy(Space.s12),
            ) {
                AiLabeledField(text("ai_provider_name"), name, { name = it }, "OpenAI / DeepSeek", palette)
                BasicText(text("ai_protocol"), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Space.s6),
                ) {
                    val protocols = listOf(
                        AiApiProtocol.OPENAI_CHAT to "OpenAI Chat",
                        AiApiProtocol.OPENAI_RESPONSES to "OpenAI Responses",
                        AiApiProtocol.ANTHROPIC to "Anthropic",
                        AiApiProtocol.GEMINI to "Gemini",
                    )
                    for ((proto, label) in protocols) {
                        AiHeaderChip(label, protocol == proto, palette) { protocol = proto }
                    }
                }
                AiLabeledField(text("ai_base_url"), baseUrl, { baseUrl = it }, "https://api.openai.com/v1", palette)
                AiLabeledField(
                    label = text("ai_api_key"),
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    placeholder = text("ai_api_key_hint"),
                    palette = palette,
                    secret = !showKey,
                    trailing = {
                        AiHeaderChip(text(if (showKey) "ai_hide_key" else "ai_show_key"), false, palette) {
                            showKey = !showKey
                        }
                    },
                )
                AiLabeledField(text("ai_models"), modelsText, { modelsText = it }, "gpt-4.1, gpt-4.1-mini", palette)

                formError?.let { err ->
                    BasicText(err, style = TextStyle(color = palette.text, fontSize = TextSize.body, fontWeight = FontWeight.Medium))
                }
                controller.testMessage?.let { msg ->
                    BasicText(msg, style = TextStyle(color = palette.text, fontSize = TextSize.body))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                    AiHeaderChip(
                        label = text(if (controller.testing) "ai_testing" else "ai_test_connection"),
                        chosen = false,
                        palette = palette,
                    ) {
                        if (!controller.testing) controller.testConnection(buildCandidate(), apiKey)
                    }
                    Spacer(Modifier.weight(1f))
                    AiHeaderChip(text("cancel"), false, palette) {
                        editingId = null
                        formError = null
                        controller.clearTestMessage()
                    }
                    AiPrimaryButton(text("save"), palette) {
                        val candidate = buildCandidate()
                        if (candidate.baseUrl.isBlank() || candidate.models.isEmpty()) {
                            formError = text("ai_fill_required")
                        } else {
                            formError = null
                            controller.saveProvider(candidate, apiKey)
                            editingId = null
                            onDone()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiLabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    palette: ToolbarPalette,
    secret: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.s4)) {
        BasicText(label, style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
        val shape = RoundedCornerShape(Space.s8)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = MinTouchTarget)
                .clip(shape)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(horizontal = Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    BasicText(placeholder, style = TextStyle(color = palette.disabled, fontSize = TextSize.bodyLarge))
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    textStyle = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge),
                    cursorBrush = SolidColor(palette.text),
                    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                )
            }
            trailing?.invoke()
        }
    }
}

@Composable
private fun AiHeaderChip(
    label: String,
    chosen: Boolean,
    palette: ToolbarPalette,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier
            .heightIn(min = 38.dp)
            .clip(shape)
            .background(if (chosen) palette.selectionBackground else Color.Transparent)
            .border(MenuSize.hairline, if (chosen) palette.selectionBackground else palette.border, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s12, vertical = Space.s6),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            maxLines = 1,
            style = TextStyle(
                color = if (chosen) palette.selectionForeground else palette.text,
                fontSize = TextSize.body,
                fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun AiIconAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    palette: ToolbarPalette,
    chosen: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier
            .size(MinTouchTarget)
            .clip(shape)
            .background(if (chosen) palette.selectionBackground else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon,
            contentDescription = label,
            modifier = Modifier.size(ToolbarSize.icon),
            colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.text),
        )
    }
}

@Composable
private fun AiPrimaryButton(
    label: String,
    palette: ToolbarPalette,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier
            .heightIn(min = MinTouchTarget)
            .clip(shape)
            .background(palette.selectionBackground)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s20),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = TextStyle(color = palette.selectionForeground, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium),
        )
    }
}
