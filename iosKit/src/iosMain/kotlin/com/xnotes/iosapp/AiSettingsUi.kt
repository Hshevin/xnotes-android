@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xnotes.ai.*
import com.xnotes.iosapp.home.LocalHome
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.kio.Uuids
import kotlinx.cinterop.CValue
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSLocale
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.preferredLanguages
import platform.Foundation.writeToURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIPasteboard
import platform.UIKit.UIViewController
import platform.UIKit.popoverPresentationController
import platform.UniformTypeIdentifiers.UTTypeJSON
import platform.UniformTypeIdentifiers.UTTypePlainText
import platform.darwin.NSObject

private const val MAX_CONFIG_FILE_BYTES = 2 * 1024 * 1024

internal fun defaultSystemInstructions(): String {
    val lang = (NSLocale.preferredLanguages.firstOrNull() as? String).orEmpty()
    return IosAiDefaults.instructions(lang)
}

internal fun aiEffortLabel(level: String): String = when (level) {
    "" -> text("ai_effort_default")
    IosAiThinking.OFF -> text("ai_effort_off")
    IosAiThinking.ON -> text("ai_effort_on")
    "minimal" -> text("ai_effort_minimal")
    "low" -> text("ai_effort_low")
    "medium" -> text("ai_effort_medium")
    "high" -> text("ai_effort_high")
    "xhigh" -> text("ai_effort_xhigh")
    else -> level
}

internal fun aiProtocolLabel(protocol: AiApiProtocol): String = when (protocol) {
    AiApiProtocol.OPENAI_CHAT -> "OpenAI Chat"
    AiApiProtocol.OPENAI_RESPONSES -> "OpenAI Responses"
    AiApiProtocol.ANTHROPIC -> "Anthropic"
    AiApiProtocol.GEMINI -> "Gemini"
}

internal fun aiThinkingFormatLabel(format: String): String = when (format) {
    IosAiThinking.OPENAI -> text("ai_format_openai")
    IosAiThinking.OPENROUTER -> text("ai_format_openrouter")
    IosAiThinking.DEEPSEEK -> text("ai_format_deepseek")
    IosAiThinking.QWEN -> text("ai_format_qwen")
    else -> text("ai_format_auto")
}

internal fun aiThinkingFormatShortLabel(format: String): String = when (format) {
    IosAiThinking.OPENAI -> text("ai_format_short_openai")
    IosAiThinking.OPENROUTER -> text("ai_format_short_openrouter")
    IosAiThinking.DEEPSEEK -> text("ai_format_short_deepseek")
    IosAiThinking.QWEN -> text("ai_format_short_qwen")
    else -> text("ai_format_short_auto")
}

private fun modelCountSummary(chatCount: Int, imageCount: Int): String {
    val chat = if (chatCount == 1) text("ai_provider_models_one") else fmt("ai_provider_models_count", chatCount)
    if (imageCount <= 0) return chat
    val img = if (imageCount == 1) text("ai_provider_image_one") else fmt("ai_provider_image_count", imageCount)
    return "$chat · $img"
}

private fun hostOf(url: String): String {
    val trimmed = url.trim()
    val sep = trimmed.indexOf("://")
    if (sep < 0) return ""
    val rest = trimmed.substring(sep + 3)
    return rest.substringBefore('/').substringBefore(':').lowercase()
}

// --- Shared Android-aligned AI UI building blocks ------------------------------------------

/** Uniform Android-aligned segmented capsule bar: 48 dp outer height with 4 dp inset track. */
@Composable
internal fun AiSegmentedBar(
    options: List<Pair<String, String>>,
    selected: String,
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier
            .height(MinTouchTarget)
            .clip(CircleShape)
            .border(MenuSize.hairline, palette.border, CircleShape)
            .padding(Space.s4)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((value, label) in options) {
            val active = value == selected
            Box(
                Modifier
                    .fillMaxHeight()
                    .widthIn(min = MinTouchTarget)
                    .clip(CircleShape)
                    .background(if (active) palette.selectionBackground else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onSelect(value) }
                    .semantics { this.selected = active }
                    .padding(horizontal = Space.s12),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    label,
                    maxLines = 1,
                    style = TextStyle(
                        color = if (active) palette.selectionForeground else palette.text,
                        fontSize = TextSize.body,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    ),
                )
            }
        }
    }
}

/**
 * Uniform action button used across every AI settings & dialog row: always occupies [MinTouchTarget]
 * (48 dp) so sibling buttons on the same row NEVER have stepped heights.
 */
@Composable
internal fun AiActionButton(
    label: String,
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    outlined: Boolean = !primary,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    val bg = when {
        primary && enabled -> palette.selectionBackground
        primary -> palette.fill
        else -> Color.Transparent
    }
    val fg = when {
        !enabled -> palette.disabled
        primary -> palette.selectionForeground
        else -> palette.text
    }
    val borderColor = when {
        primary && enabled -> palette.selectionBackground
        outlined -> palette.border
        else -> Color.Transparent
    }
    Box(
        modifier
            .height(MinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .height(ToolbarSize.circle)
                .clip(shape)
                .background(bg)
                .then(if (borderColor != Color.Transparent) Modifier.border(MenuSize.hairline, borderColor, shape) else Modifier)
                .padding(horizontal = if (primary) Space.s16 else Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s6, Alignment.CenterHorizontally),
        ) {
            if (icon != null) {
                Image(icon, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(fg))
            }
            BasicText(
                label,
                maxLines = 1,
                style = TextStyle(
                    color = fg,
                    fontSize = TextSize.body,
                    fontWeight = if (primary) FontWeight.Medium else FontWeight.Normal,
                ),
            )
        }
    }
}

/** Compact Android-style pill inside a 48 dp hit target (matches Android AiModelChip / AiSearchToggle). */
@Composable
internal fun AiCompactPill(
    label: String,
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    leading: ImageVector? = null,
    trailing: ImageVector? = null,
    onClick: () -> Unit,
) {
    val fg = if (active) palette.selectionForeground else palette.text
    Box(
        modifier
            .height(MinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .height(HomeSize.chip)
                .clip(CircleShape)
                .background(if (active) palette.selectionBackground else Color.Transparent)
                .border(MenuSize.hairline, if (active) palette.selectionBackground else palette.border, CircleShape)
                .padding(start = Space.s12, end = if (trailing != null) Space.s8 else Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s6),
        ) {
            if (leading != null) {
                Image(leading, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(fg))
            }
            BasicText(
                label,
                Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = fg, fontSize = TextSize.label, fontWeight = if (active) FontWeight.Medium else FontWeight.Normal),
            )
            if (trailing != null) {
                Image(trailing, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(if (active) fg else palette.secondary))
            }
        }
    }
}

@Composable
private fun AiSettingsGroup(
    title: String,
    note: String? = null,
    palette: ToolbarPalette,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(Space.s12)
    Column(verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        BasicText(
            title,
            Modifier.padding(start = Space.s4).semantics { heading() },
            style = TextStyle(color = palette.secondary, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s12),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
            content = content,
        )
        if (!note.isNullOrBlank()) {
            BasicText(
                note,
                Modifier.padding(horizontal = Space.s4),
                style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
            )
        }
    }
}

@Composable
private fun AiDivider(palette: ToolbarPalette) {
    Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
}

@Composable
private fun AiBannerBox(message: String, palette: ToolbarPalette) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(palette.fill)
            .border(MenuSize.hairline, palette.border, shape)
            .padding(Space.s12),
    ) {
        BasicText(message, style = TextStyle(color = palette.text, fontSize = TextSize.body))
    }
}

@Composable
internal fun AiSwitchRow(
    title: String,
    detail: String?,
    checked: Boolean,
    palette: ToolbarPalette,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .clip(RoundedCornerShape(Space.s8))
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = Space.s4, vertical = Space.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s12),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s2)) {
            BasicText(title, style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
            if (!detail.isNullOrBlank()) {
                BasicText(detail, style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
            }
        }
        Box(
            Modifier.size(MenuSize.switchWidth, MenuSize.switchHeight).drawBehind {
                val r = size.height / 2f
                drawRoundRect(if (checked) palette.text else palette.fill, cornerRadius = CornerRadius(r))
                if (!checked) {
                    drawRoundRect(
                        palette.border,
                        cornerRadius = CornerRadius(r),
                        style = Stroke(MenuSize.hairline.toPx()),
                    )
                }
                val inset = Space.s2.toPx() + MenuSize.hairline.toPx()
                drawCircle(
                    if (checked) palette.menu else palette.secondary,
                    r - inset,
                    Offset(if (checked) size.width - r else r, r),
                )
            },
        )
    }
}

@Composable
internal fun AiTextFieldBox(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    singleLine: Boolean = true,
    minHeight: Dp = MinTouchTarget,
    secret: Boolean = false,
    mono: Boolean = false,
    numeric: Boolean = false,
    onDone: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Space.s4)) {
        if (label.isNotEmpty()) {
            BasicText(label, style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
        }
        val shape = RoundedCornerShape(Space.s8)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .clip(shape)
                .background(palette.fill)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(horizontal = Space.s12, vertical = if (singleLine) 0.dp else Space.s12),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            Box(Modifier.weight(1f), contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    BasicText(
                        placeholder,
                        style = TextStyle(
                            color = palette.disabled,
                            fontSize = if (mono) TextSize.label else TextSize.bodyLarge,
                            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                        ),
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = singleLine,
                    textStyle = TextStyle(
                        color = palette.text,
                        fontSize = if (mono) TextSize.label else TextSize.bodyLarge,
                        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                    ),
                    cursorBrush = SolidColor(palette.text),
                    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text,
                        imeAction = if (onDone != null) ImeAction.Done else ImeAction.Default,
                    ),
                    keyboardActions = if (onDone != null) KeyboardActions(onDone = { onDone() }) else KeyboardActions.Default,
                )
            }
            trailing?.invoke()
        }
        if (!supporting.isNullOrBlank()) {
            BasicText(supporting, style = TextStyle(color = palette.secondary, fontSize = TextSize.caption))
        }
    }
}

// --- Preferences entry row (matching Android AskAi.kt AiSettingsRow) -----------------------

@Composable
internal fun AiSettingsPreferencesRow(
    dark: Boolean,
    controller: AiController = sharedAiController,
) {
    val hp = LocalHome.current
    val palette = ToolbarPalette.forTheme(dark)
    var open by remember { mutableStateOf(false) }
    val settings = controller.settings
    val summary = remember(settings) {
        if (settings.providers.isEmpty()) {
            text("ai_settings_not_set")
        } else {
            val active = settings.activeProvider()
            val model = settings.resolvedModel().ifBlank { text("ai_settings_no_model") }
            listOfNotNull(
                active?.label?.takeIf { settings.providers.size > 1 },
                model,
                settings.thinkingEffort.takeIf { it.isNotEmpty() }?.let { "${text("ai_thinking_label")}: ${aiEffortLabel(it)}" },
            ).joinToString(" · ")
        }
    }
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    Row(
        Modifier
            .fillMaxWidth()
            .widthIn(max = 640.dp)
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(hp.surface)
            .border(HomeSize.hairline, hp.border, shape)
            .clickable(role = Role.Button) { open = true }
            .padding(horizontal = Space.s16, vertical = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s12),
    ) {
        Image(XnotesIcons.ai, null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(hp.text))
        Column(Modifier.weight(1f)) {
            BasicText(text("ai_settings_row"), style = TextStyle(color = hp.text, fontSize = TextSize.bodyLarge))
            BasicText(
                summary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = hp.textDim, fontSize = TextSize.label),
            )
        }
        Image(XnotesIcons.next, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(hp.textDim))
    }

    if (open) AiSettingsDialog(controller, palette) { open = false }
}

@Composable
internal fun AiSettingsDialog(controller: AiController, palette: ToolbarPalette, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val dialogShape = RoundedCornerShape(HomeSize.sheetCorner)
        Column(
            Modifier
                .widthIn(max = 660.dp)
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.9f)
                .clip(dialogShape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, dialogShape),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(MinTouchTarget + Space.s8)
                    .padding(horizontal = Space.s4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AiIconAction(XnotesIcons.close, text("close"), palette, onClick = onDismiss)
                BasicText(
                    text("ai_settings"),
                    Modifier.weight(1f).padding(start = Space.s4).semantics { heading() },
                    style = TextStyle(color = palette.text, fontSize = TextSize.heading, fontWeight = FontWeight.Bold),
                )
            }
            AiDivider(palette)
            AiSettingsPane(
                controller = controller,
                palette = palette,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

// --- Full AI Settings Pane (Visual + JSON, matching Android AskAi.kt AiSettings) -----------

@Composable
internal fun AiSettingsPane(
    controller: AiController,
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
) {
    val settings = controller.settings
    var jsonMode by remember { mutableStateOf(false) }
    var showKeys by remember { mutableStateOf(false) }
    var jsonText by remember { mutableStateOf("") }
    var renderedJson by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var maxTokensText by remember(settings.maxTokens) { mutableStateOf(settings.maxTokens.toString()) }
    var editingProvider by remember { mutableStateOf<Pair<AiProviderConfig, Boolean>?>(null) }
    var defaultModelPickerOpen by remember { mutableStateOf(false) }
    var imageModelPickerOpen by remember { mutableStateOf(false) }
    var confirmClearAll by remember { mutableStateOf(false) }
    val many = settings.providers.size > 1
    val defaultPrompt = remember { defaultSystemInstructions() }

    fun syncJsonFromController(reveal: Boolean = showKeys) {
        val exported = controller.exportConfigJson(includeKeys = reveal, includeEffectiveThinking = true)
        jsonText = exported
        renderedJson = exported
    }

    fun switchMode(toJson: Boolean) {
        if (toJson == jsonMode) return
        error = ""
        notice = ""
        if (toJson) {
            val parsedTokens = maxTokensText.trim().toIntOrNull()
            if (parsedTokens == null || parsedTokens !in IosAiDefaults.MIN_MAX_TOKENS..IosAiDefaults.MAX_MAX_TOKENS) {
                error = fmt("ai_max_tokens_invalid", IosAiDefaults.MIN_MAX_TOKENS, IosAiDefaults.MAX_MAX_TOKENS)
                return
            }
            if (parsedTokens != settings.maxTokens) {
                controller.updateSettings { it.copy(maxTokens = parsedTokens) }
            }
            syncJsonFromController(showKeys)
            jsonMode = true
        } else {
            if (jsonText != renderedJson) {
                controller.applyConfigJson(jsonText, IosAiConfigFile.ImportMode.REPLACE, defaultPrompt)
                    .onSuccess { updated ->
                        maxTokensText = updated.maxTokens.toString()
                        jsonMode = false
                    }
                    .onFailure {
                        error = it.message ?: text("ai_settings_invalid")
                    }
            } else {
                jsonMode = false
            }
        }
    }

    editingProvider?.let { (provider, isNew) ->
        AiProviderEditorDialog(
            initial = provider,
            initialApiKey = if (isNew) "" else controller.keyFor(provider.id),
            isNew = isNew,
            controller = controller,
            palette = palette,
            onDismiss = { editingProvider = null },
            onDelete = {
                controller.deleteProvider(provider.id)
                editingProvider = null
            },
            onSave = { edited, apiKey ->
                controller.saveProvider(edited, apiKey, clearKeyWhenBlank = !isNew)
                editingProvider = null
            },
        )
    }

    if (defaultModelPickerOpen) {
        AiChoiceDialog(
            title = text("ai_default_model"),
            palette = palette,
            onDismiss = { defaultModelPickerOpen = false },
        ) {
            for (p in settings.providers.filter { it.modelChoices.isNotEmpty() }) {
                BasicText(
                    p.label,
                    Modifier.padding(horizontal = Space.s12, vertical = Space.s6),
                    style = TextStyle(color = palette.secondary, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
                )
                for (m in p.modelChoices) {
                    val chosen = p.id == settings.activeProviderId && m == settings.resolvedModel()
                    AiSelectListRow(m, chosen, palette) {
                        controller.selectProvider(p.id, m)
                        defaultModelPickerOpen = false
                    }
                }
            }
        }
    }

    if (imageModelPickerOpen) {
        val painters = settings.providers.filter { it.imageChoices.isNotEmpty() }
        AiChoiceDialog(
            title = text("ai_settings_image"),
            palette = palette,
            onDismiss = { imageModelPickerOpen = false },
        ) {
            AiSelectListRow(text("ai_image_none"), settings.imageProviderId.isBlank() || settings.imageModel.isBlank(), palette) {
                controller.updateSettings { it.copy(imageProviderId = "", imageModel = "") }
                imageModelPickerOpen = false
            }
            for (p in painters) {
                BasicText(
                    p.label,
                    Modifier.padding(horizontal = Space.s12, vertical = Space.s6),
                    style = TextStyle(color = palette.secondary, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
                )
                for (m in p.imageChoices) {
                    val chosen = p.id == settings.imageProviderId && m == settings.imageModel
                    AiSelectListRow(m, chosen, palette) {
                        controller.updateSettings { it.copy(imageProviderId = p.id, imageModel = m) }
                        imageModelPickerOpen = false
                    }
                }
            }
        }
    }

    Column(modifier) {
        Box(Modifier.fillMaxWidth().padding(horizontal = Space.s16, vertical = Space.s8)) {
            AiSegmentedBar(
                options = listOf(
                    "visual" to text("ai_settings_mode_visual"),
                    "json" to text("ai_settings_mode_json"),
                ),
                selected = if (jsonMode) "json" else "visual",
                palette = palette,
                modifier = Modifier.fillMaxWidth(),
            ) { switchMode(it == "json") }
        }
        AiDivider(palette)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s16),
        ) {
            if (error.isNotEmpty()) AiBannerBox(error, palette)
            if (notice.isNotEmpty() && error.isEmpty()) AiBannerBox(notice, palette)

            if (jsonMode) {
                AiJsonConfigSection(
                    controller = controller,
                    jsonText = jsonText,
                    renderedJson = renderedJson,
                    showKeys = showKeys,
                    defaultInstructions = defaultPrompt,
                    palette = palette,
                    onJsonChange = { jsonText = it; error = ""; notice = "" },
                    onShowKeysChange = { reveal ->
                        error = ""
                        notice = ""
                        if (jsonText != renderedJson) {
                            controller.applyConfigJson(jsonText, IosAiConfigFile.ImportMode.REPLACE, defaultPrompt)
                                .onSuccess { updated ->
                                    maxTokensText = updated.maxTokens.toString()
                                    showKeys = reveal
                                    syncJsonFromController(reveal)
                                }
                                .onFailure { error = it.message ?: text("ai_settings_invalid") }
                        } else {
                            showKeys = reveal
                            syncJsonFromController(reveal)
                        }
                    },
                    onApplied = { updated, message ->
                        maxTokensText = updated.maxTokens.toString()
                        syncJsonFromController(showKeys)
                        error = ""
                        notice = message
                    },
                    onDiscard = {
                        syncJsonFromController(showKeys)
                        error = ""
                        notice = ""
                    },
                    onError = { error = it; notice = "" },
                    onNotice = { notice = it; error = "" },
                )
            } else {
                // 1. Model providers
                AiSettingsGroup(
                    title = text("ai_settings_providers"),
                    note = text("ai_settings_providers_note"),
                    palette = palette,
                ) {
                    if (settings.providers.isEmpty()) {
                        BasicText(text("ai_providers_empty"), style = TextStyle(color = palette.secondary, fontSize = TextSize.body))
                    } else {
                        Column {
                            settings.providers.forEachIndexed { idx, p ->
                                if (idx > 0) AiDivider(palette)
                                AiProviderListRow(
                                    provider = p,
                                    isDefault = many && p.id == settings.activeProviderId,
                                    palette = palette,
                                ) { editingProvider = p to false }
                            }
                        }
                    }
                    AiActionButton(
                        label = text("ai_provider_add"),
                        palette = palette,
                        icon = XnotesIcons.plus,
                        enabled = settings.providers.size < IosAiDefaults.MAX_PROVIDERS,
                    ) {
                        val fresh = AiProviderConfig(
                            id = Uuids.random(),
                            name = "",
                            protocol = AiApiProtocol.OPENAI_CHAT,
                            baseUrl = "",
                            models = emptyList(),
                            defaultModel = "",
                            thinkingFormat = IosAiThinking.AUTO,
                        )
                        editingProvider = fresh to true
                    }
                }

                // 2. New chat defaults
                AiSettingsGroup(
                    title = text("ai_settings_new_chat"),
                    note = text("ai_settings_new_chat_note"),
                    palette = palette,
                ) {
                    val activeProvider = settings.activeProvider()
                    val defaultModelLabel = if (settings.resolvedModel().isBlank()) {
                        text("ai_settings_no_model")
                    } else {
                        listOfNotNull(activeProvider?.label?.takeIf { many }, settings.resolvedModel()).joinToString(" · ")
                    }
                    val hasAnyModel = settings.providers.any { it.modelChoices.isNotEmpty() }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .clip(RoundedCornerShape(Space.s8))
                            .clickable(enabled = hasAnyModel, role = Role.Button) { defaultModelPickerOpen = true }
                            .padding(horizontal = Space.s4),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        BasicText(
                            text("ai_default_model"),
                            Modifier.weight(1f),
                            style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge),
                        )
                        BasicText(
                            defaultModelLabel,
                            Modifier.widthIn(max = 240.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                        )
                        Image(XnotesIcons.chevronDown, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.secondary))
                    }
                    AiDivider(palette)
                    BasicText(text("ai_thinking_default"), style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
                    val efforts = settings.availableEfforts()
                    AiSegmentedBar(
                        options = efforts.map { it to aiEffortLabel(it) },
                        selected = settings.thinkingEffort,
                        palette = palette,
                        modifier = Modifier.fillMaxWidth(),
                    ) { controller.setThinkingEffort(it) }
                }

                // 3. Output limit
                val maxTokensParsed = maxTokensText.trim().toIntOrNull()
                val maxTokensOutOfRange = maxTokensParsed == null || maxTokensParsed !in IosAiDefaults.MIN_MAX_TOKENS..IosAiDefaults.MAX_MAX_TOKENS
                AiSettingsGroup(
                    title = text("ai_settings_output"),
                    palette = palette,
                ) {
                    AiTextFieldBox(
                        label = text("ai_max_tokens"),
                        value = maxTokensText,
                        onValueChange = { raw ->
                            val clean = raw.filter(Char::isDigit).take(6)
                            maxTokensText = clean
                            val parsed = clean.toIntOrNull()
                            if (parsed != null && parsed in IosAiDefaults.MIN_MAX_TOKENS..IosAiDefaults.MAX_MAX_TOKENS) {
                                error = ""
                                controller.updateSettings { it.copy(maxTokens = parsed) }
                            }
                        },
                        placeholder = IosAiDefaults.DEFAULT_MAX_TOKENS.toString(),
                        palette = palette,
                        supporting = if (maxTokensOutOfRange) {
                            fmt("ai_max_tokens_invalid", IosAiDefaults.MIN_MAX_TOKENS, IosAiDefaults.MAX_MAX_TOKENS)
                        } else {
                            fmt("ai_max_tokens_note", IosAiDefaults.MIN_MAX_TOKENS, IosAiDefaults.MAX_MAX_TOKENS)
                        },
                        numeric = true,
                    )
                }

                AiSettingsGroup(title = text("ai_attachment"), palette = palette) {
                    AiSwitchRow(text("ai_auto_pdf"), text("ai_auto_pdf_note"), settings.attachPdfByDefault, palette) { on ->
                        controller.updateSettings { it.copy(attachPdfByDefault = on) }
                    }
                }
                AiSettingsGroup(title = text("ai_web"), note = text("ai_web_note"), palette = palette) {
                    var searchKey by remember { mutableStateOf("") }
                    AiTextFieldBox(text("ai_search_key"), searchKey, { searchKey = it }, text(
                        if (controller.hasSearchKey) "ai_key_saved" else "ai_api_key_hint"
                    ), palette, secret = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                        AiActionButton(text("save"), palette, primary = true, enabled = searchKey.isNotBlank()) {
                            if (controller.saveSearchKey(searchKey)) { searchKey = ""; error = "" }
                            else error = text("ai_search_key_error")
                        }
                        if (controller.hasSearchKey) AiActionButton(text("delete"), palette) {
                            if (controller.saveSearchKey("")) { searchKey = ""; error = "" }
                            else error = text("ai_search_key_error")
                        }
                    }
                }

                AiSettingsGroup(
                    title = text("ai_settings_personal"),
                    note = text("ai_instructions_note"),
                    palette = palette,
                ) {
                    AiTextFieldBox(
                        label = text("ai_instructions"),
                        value = settings.systemPrompt,
                        onValueChange = { next ->
                            controller.updateSettings { it.copy(systemPrompt = next.take(IosAiDefaults.MAX_INSTRUCTIONS)) }
                        },
                        placeholder = text("ai_instructions_hint"),
                        palette = palette,
                        supporting = "${settings.systemPrompt.length} / ${IosAiDefaults.MAX_INSTRUCTIONS}",
                        singleLine = false,
                        minHeight = 112.dp,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                        verticalArrangement = Arrangement.spacedBy(Space.s4),
                    ) {
                        AiActionButton(text("ai_instructions_restore_zh"), palette, icon = XnotesIcons.restore) {
                            controller.updateSettings { it.copy(systemPrompt = IosAiDefaults.INSTRUCTIONS_ZH) }
                        }
                        AiActionButton(text("ai_instructions_restore_en"), palette, icon = XnotesIcons.restore) {
                            controller.updateSettings { it.copy(systemPrompt = IosAiDefaults.INSTRUCTIONS_EN) }
                        }
                        AiActionButton(
                            text("ai_instructions_clear"),
                            palette,
                            icon = XnotesIcons.close,
                            enabled = settings.systemPrompt.isNotEmpty(),
                        ) {
                            controller.updateSettings { it.copy(systemPrompt = "") }
                        }
                    }
                }

                // 5. Image model (if any provider declares image models)
                val painters = settings.providers.filter { it.imageChoices.isNotEmpty() }
                if (painters.isNotEmpty()) {
                    AiSettingsGroup(title = text("ai_settings_image"), palette = palette) {
                        val imageLabel = if (settings.imageProviderId.isBlank() || settings.imageModel.isBlank()) {
                            text("ai_image_none")
                        } else {
                            listOfNotNull(
                                settings.providerOf(settings.imageProviderId)?.label?.takeIf { many },
                                settings.imageModel,
                            ).joinToString(" · ")
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = MinTouchTarget)
                                .clip(RoundedCornerShape(Space.s8))
                                .clickable(role = Role.Button) { imageModelPickerOpen = true }
                                .padding(horizontal = Space.s4),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.s8),
                        ) {
                            BasicText(
                                text("ai_default_image_model"),
                                Modifier.weight(1f),
                                style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge),
                            )
                            BasicText(
                                imageLabel,
                                Modifier.widthIn(max = 240.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.secondary, fontSize = TextSize.body),
                            )
                            Image(XnotesIcons.chevronDown, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.secondary))
                        }
                    }
                }

                // Privacy & Clear all settings
                BasicText(text("ai_settings_privacy"), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                if (confirmClearAll) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                        BasicText(
                            text("ai_settings_clear_confirm"),
                            style = TextStyle(color = palette.text, fontSize = TextSize.body),
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AiActionButton(text("cancel"), palette) { confirmClearAll = false }
                            AiActionButton(text("ai_settings_clear_do"), palette, primary = true) {
                                controller.clearAllSettings()
                                maxTokensText = controller.settings.maxTokens.toString()
                                confirmClearAll = false
                                notice = text("ai_settings_cleared")
                                error = ""
                            }
                        }
                    }
                } else {
                    AiActionButton(text("ai_settings_clear"), palette, icon = XnotesIcons.trash) {
                        confirmClearAll = true
                    }
                }
            }
        }
    }
}

@Composable
private fun AiProviderListRow(
    provider: AiProviderConfig,
    isDefault: Boolean,
    palette: ToolbarPalette,
    onClick: () -> Unit,
) {
    val host = hostOf(provider.baseUrl).takeIf { it.isNotEmpty() && !it.equals(provider.label, ignoreCase = true) }.orEmpty()
    val counts = modelCountSummary(provider.modelChoices.size, provider.imageChoices.size)
    val subtitle = listOf(host, aiProtocolLabel(provider.protocol), counts).filter { it.isNotEmpty() }.joinToString(" · ")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(Space.s8))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s8, vertical = Space.s6),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s8),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s2)) {
            BasicText(
                provider.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium),
            )
            BasicText(
                subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
            )
        }
        if (isDefault) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(palette.selectionBackground)
                    .padding(horizontal = Space.s8, vertical = Space.s2),
            ) {
                BasicText(
                    text("ai_model_default"),
                    style = TextStyle(color = palette.selectionForeground, fontSize = TextSize.caption, fontWeight = FontWeight.Medium),
                )
            }
        }
        Image(XnotesIcons.next, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(palette.secondary))
    }
}

// --- JSON Config Section (Import File / Paste / Export / Copy / Direct Edit) ---------------

@Composable
private fun AiJsonConfigSection(
    controller: AiController,
    jsonText: String,
    renderedJson: String,
    showKeys: Boolean,
    defaultInstructions: String,
    palette: ToolbarPalette,
    onJsonChange: (String) -> Unit,
    onShowKeysChange: (Boolean) -> Unit,
    onApplied: (AiSettings, String) -> Unit,
    onDiscard: () -> Unit,
    onError: (String) -> Unit,
    onNotice: (String) -> Unit,
) {
    val uiController = LocalUIViewController.current
    var pendingImportJson by remember { mutableStateOf<String?>(null) }
    var showExportDialog by remember { mutableStateOf(false) }

    pendingImportJson?.let { raw ->
        fun applyImport(mode: IosAiConfigFile.ImportMode) {
            pendingImportJson = null
            if (mode == IosAiConfigFile.ImportMode.MERGE && jsonText != renderedJson) {
                val pre = controller.applyConfigJson(jsonText, IosAiConfigFile.ImportMode.REPLACE, defaultInstructions)
                if (pre.isFailure) {
                    onError(pre.exceptionOrNull()?.message ?: text("ai_settings_invalid"))
                    return
                }
            }
            controller.applyConfigJson(raw, mode, defaultInstructions)
                .onSuccess { updated -> onApplied(updated, text("ai_config_imported")) }
                .onFailure { onError(it.message ?: text("ai_settings_invalid")) }
        }
        AiConfirmDialog(
            title = text("ai_config_import_title"),
            body = text("ai_config_import_note"),
            palette = palette,
            onDismiss = { pendingImportJson = null },
        ) {
            AiActionButton(text("cancel"), palette) { pendingImportJson = null }
            AiActionButton(text("ai_config_import_replace"), palette) { applyImport(IosAiConfigFile.ImportMode.REPLACE) }
            AiActionButton(text("ai_config_import_merge"), palette, primary = true) { applyImport(IosAiConfigFile.ImportMode.MERGE) }
        }
    }

    if (showExportDialog) {
        fun exportNow(includeKeys: Boolean) {
            showExportDialog = false
            if (jsonText != renderedJson) {
                val res = controller.applyConfigJson(jsonText, IosAiConfigFile.ImportMode.REPLACE, defaultInstructions)
                if (res.isFailure) {
                    onError(res.exceptionOrNull()?.message ?: text("ai_settings_invalid"))
                    return
                }
            }
            val payload = controller.exportConfigJson(includeKeys = includeKeys, includeEffectiveThinking = true)
            if (!shareAiConfigFile(uiController, payload)) {
                onError(text("ai_config_io_failed"))
            }
        }
        AiConfirmDialog(
            title = text("ai_config_export_title"),
            body = text("ai_config_export_note"),
            palette = palette,
            onDismiss = { showExportDialog = false },
        ) {
            AiActionButton(text("cancel"), palette) { showExportDialog = false }
            AiActionButton(text("ai_config_export_with_keys"), palette) { exportNow(true) }
            AiActionButton(text("ai_config_export_redacted"), palette, primary = true) { exportNow(false) }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s12)) {
        AiSwitchRow(
            title = text("ai_config_show_keys"),
            detail = text("ai_config_json_note"),
            checked = showKeys,
            palette = palette,
            onChange = onShowKeysChange,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
            verticalArrangement = Arrangement.spacedBy(Space.s4),
        ) {
            AiActionButton(text("ai_config_import_file"), palette, icon = XnotesIcons.importDoc) {
                presentAiConfigPicker(uiController) { loaded ->
                    if (loaded == null) onError(text("ai_config_io_failed"))
                    else pendingImportJson = loaded
                }
            }
            AiActionButton(text("ai_config_paste_import"), palette, icon = XnotesIcons.paste) {
                val clip = UIPasteboard.generalPasteboard.string?.trim().orEmpty()
                if (clip.isEmpty()) onError(text("ai_config_clipboard_empty"))
                else pendingImportJson = clip
            }
            AiActionButton(text("ai_config_export"), palette, icon = XnotesIcons.share) {
                showExportDialog = true
            }
            AiActionButton(text("ai_config_copy"), palette, icon = XnotesIcons.copy) {
                UIPasteboard.generalPasteboard.string = jsonText
                onNotice(text(if (showKeys) "ai_config_copied_with_keys" else "ai_config_copied"))
            }
            if (jsonText != renderedJson) {
                AiActionButton(text("ai_config_discard"), palette, icon = XnotesIcons.restore, onClick = onDiscard)
                AiActionButton(text("ai_config_apply"), palette, primary = true, icon = XnotesIcons.check) {
                    controller.applyConfigJson(jsonText, IosAiConfigFile.ImportMode.REPLACE, defaultInstructions)
                        .onSuccess { updated -> onApplied(updated, text("ai_config_applied")) }
                        .onFailure { onError(it.message ?: text("ai_settings_invalid")) }
                }
            }
        }
        AiTextFieldBox(
            label = "",
            value = jsonText,
            onValueChange = onJsonChange,
            placeholder = "{ \"version\": 1, ... }",
            palette = palette,
            singleLine = false,
            minHeight = 280.dp,
            mono = true,
        )
    }
}

private var activeConfigPickerDelegate: NSObject? = null

private fun presentAiConfigPicker(controller: UIViewController, onPicked: (String?) -> Unit) {
    val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeJSON, UTTypePlainText), asCopy = true)
    picker.allowsMultipleSelection = false
    val delegate = object : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            activeConfigPickerDelegate = null
            val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL
            if (url == null) {
                onPicked(null)
                return
            }
            val data = NSData.dataWithContentsOfURL(url)
            if (data == null || data.length.toInt() > MAX_CONFIG_FILE_BYTES) {
                onPicked(null)
                return
            }
            val str = NSString.create(data = data, encoding = NSUTF8StringEncoding) as? String
            onPicked(str)
        }

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
            activeConfigPickerDelegate = null
        }
    }
    activeConfigPickerDelegate = delegate
    picker.delegate = delegate
    controller.presentViewController(picker, animated = true, completion = null)
}

private fun shareAiConfigFile(controller: UIViewController, json: String): Boolean {
    val path = NSTemporaryDirectory() + "xnotes-ai-config.json"
    val url = NSURL.fileURLWithPath(path)
    val ns = NSString.create(string = json)
    val ok = ns.writeToURL(url, atomically = true, encoding = NSUTF8StringEncoding, error = null)
    if (!ok) return false
    val activity = UIActivityViewController(activityItems = listOf(url), applicationActivities = null)
    activity.popoverPresentationController?.let { pop ->
        pop.sourceView = controller.view
        val bounds = controller.view.bounds
        val rect: CValue<platform.CoreGraphics.CGRect> = bounds.useContents {
            CGRectMake(size.width / 2.0, size.height / 2.0, 1.0, 1.0)
        }
        pop.sourceRect = rect
    }
    controller.presentViewController(activity, animated = true, completion = null)
    return true
}

// --- Full Provider Editor Dialog (matching Android AskAi.kt AiProviderEditor) --------------

@Composable
private fun AiProviderEditorDialog(
    initial: AiProviderConfig,
    initialApiKey: String,
    isNew: Boolean,
    controller: AiController,
    palette: ToolbarPalette,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onSave: (AiProviderConfig, String) -> Unit,
) {
    var provider by remember(initial.id) { mutableStateOf(initial) }
    var apiKey by remember(initial.id) { mutableStateOf(initialApiKey) }
    var showKey by remember { mutableStateOf(false) }
    var newModel by remember { mutableStateOf("") }
    var newImage by remember { mutableStateOf("") }
    var presetPickerOpen by remember { mutableStateOf(false) }
    var formatPickerOpen by remember { mutableStateOf(false) }
    var configuringModel by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf("") }
    var fetchCall by remember { mutableStateOf<AiCallHandle?>(null) }
    var fetchedModels by remember { mutableStateOf<List<String>?>(null) }
    var fetchError by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        controller.clearTestMessage()
        onDispose { fetchCall?.cancel() }
    }

    val presets = remember { AiProviderPresets.presets() }

    fun changeServer(next: AiProviderConfig) {
        if (!sameAiServer(provider.baseUrl, next.baseUrl)) {
            apiKey = ""
            showKey = false
            fetchCall?.cancel()
            fetchCall = null
            fetchedModels = null
            controller.clearTestMessage()
        }
        provider = next
    }

    fun setChatModels(list: List<String>): Boolean {
        val clean = list.map(String::trim).filter(String::isNotEmpty).distinct()
        if (clean.size > IosAiDefaults.MAX_MODELS && clean.size > provider.modelChoices.size) {
            formError = fmt("ai_models_limit_reached", IosAiDefaults.MAX_MODELS)
            return false
        }
        val nextDefault = provider.defaultModel.takeIf { it in clean } ?: clean.firstOrNull().orEmpty()
        provider = provider.copy(models = clean, defaultModel = nextDefault)
        return true
    }

    fun setImageModels(list: List<String>): Boolean {
        val clean = list.map(String::trim).filter(String::isNotEmpty).distinct()
        if (clean.size > IosAiDefaults.MAX_MODELS && clean.size > provider.imageChoices.size) {
            formError = fmt("ai_models_limit_reached", IosAiDefaults.MAX_MODELS)
            return false
        }
        provider = provider.copy(imageModels = clean)
        return true
    }

    fun addChatModel() {
        val trimmed = newModel.trim()
        if (trimmed.isNotEmpty() && setChatModels(provider.modelChoices + trimmed)) newModel = ""
    }

    fun addImageModel() {
        val trimmed = newImage.trim()
        if (trimmed.isNotEmpty() && setImageModels(provider.imageChoices + trimmed)) newImage = ""
    }

    fun buildClean(includePendingFields: Boolean = false): AiProviderConfig {
        val pendingChat = if (includePendingFields) newModel.trim().takeIf { it.isNotEmpty() } else null
        val pendingImage = if (includePendingFields) newImage.trim().takeIf { it.isNotEmpty() } else null
        val chat = (provider.modelChoices + listOfNotNull(pendingChat)).distinct()
        val imgs = (provider.imageChoices + listOfNotNull(pendingImage)).distinct()
        return provider.copy(
            name = provider.name.trim(),
            baseUrl = provider.baseUrl.trim(),
            models = chat,
            defaultModel = provider.defaultModel.trim().takeIf { it in chat } ?: chat.firstOrNull().orEmpty(),
            imageModels = imgs,
        )
    }

    fun commitDone() {
        val clean = buildClean(includePendingFields = true)
        if (clean.baseUrl.isBlank() || (clean.models.isEmpty() && clean.imageModels.isEmpty())) {
            formError = text("ai_fill_required")
            return
        }
        formError = ""
        onSave(clean, apiKey.trim())
    }

    if (presetPickerOpen) {
        AiChoiceDialog(text("ai_provider_preset"), palette, onDismiss = { presetPickerOpen = false }) {
            for (preset in presets) {
                val chosen = preset.baseUrl.trimEnd('/') == provider.baseUrl.trim().trimEnd('/')
                AiSelectListRow(preset.name, chosen, palette) {
                    val keepCustomName = provider.name.isNotBlank() && presets.none { it.name == provider.name.trim() }
                    changeServer(provider.copy(
                        name = if (keepCustomName) provider.name else preset.name,
                        protocol = preset.protocol,
                        baseUrl = preset.baseUrl,
                        thinkingFormat = preset.thinkingFormat,
                        models = provider.modelChoices.ifEmpty { preset.models },
                        defaultModel = provider.defaultModel.ifBlank { preset.defaultModel },
                    ))
                    presetPickerOpen = false
                }
            }
        }
    }

    if (formatPickerOpen) {
        AiChoiceDialog(text("ai_thinking_format"), palette, onDismiss = { formatPickerOpen = false }) {
            for (f in IosAiThinking.FORMATS) {
                AiSelectListRow(aiThinkingFormatLabel(f), f == provider.thinkingFormat, palette) {
                    provider = provider.copy(thinkingFormat = f)
                    formatPickerOpen = false
                }
            }
        }
    }

    fetchedModels?.let { available ->
        AiModelPickerDialog(
            available = available,
            chatModels = provider.modelChoices,
            imageModels = provider.imageChoices,
            palette = palette,
            onToggle = { id, isImage ->
                if (isImage) {
                    val cur = provider.imageChoices
                    setImageModels(if (id in cur) cur - id else cur + id)
                } else {
                    val cur = provider.modelChoices
                    setChatModels(if (id in cur) cur - id else cur + id)
                }
            },
            onDismiss = { fetchedModels = null },
        )
    }

    configuringModel?.let { modelName ->
        val providerLevels = provider.thinkingLevels ?: IosAiThinking.defaultLevels(provider.thinkingFormat, provider.baseUrl)
        AiModelOverrideDialog(
            modelName = modelName,
            initial = provider.modelOverrides[modelName],
            providerLevels = providerLevels,
            palette = palette,
            onDismiss = { configuringModel = null },
            onSave = { override ->
                val next = LinkedHashMap(provider.modelOverrides)
                if (override == null) next.remove(modelName) else next[modelName] = override
                provider = provider.copy(modelOverrides = next)
                configuringModel = null
            },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Column(
            Modifier
                .widthIn(max = 620.dp)
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.88f)
                .clip(shape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(MinTouchTarget + Space.s8)
                    .padding(horizontal = Space.s8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s4),
            ) {
                AiIconAction(XnotesIcons.close, text("cancel"), palette, onClick = onDismiss)
                BasicText(
                    text(if (isNew) "ai_provider_add" else "ai_provider_edit"),
                    Modifier.weight(1f).semantics { heading() },
                    style = TextStyle(color = palette.text, fontSize = TextSize.heading, fontWeight = FontWeight.Bold),
                )
                AiActionButton(text("ai_provider_done"), palette, primary = true, onClick = ::commitDone)
            }
            AiDivider(palette)

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(Space.s16),
                verticalArrangement = Arrangement.spacedBy(Space.s16),
            ) {
                if (formError.isNotEmpty()) AiBannerBox(formError, palette)

                // Provider info
                AiSettingsGroup(title = text("ai_provider_details"), palette = palette) {
                    val matchedPreset = presets.firstOrNull { it.baseUrl.trimEnd('/') == provider.baseUrl.trim().trimEnd('/') }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .clip(RoundedCornerShape(Space.s8))
                            .clickable(role = Role.Button) { presetPickerOpen = true }
                            .padding(horizontal = Space.s4),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        Column(Modifier.weight(1f)) {
                            BasicText(text("ai_provider_preset"), style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
                            BasicText(text("ai_provider_preset_note"), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                        }
                        BasicText(
                            matchedPreset?.name ?: text("ai_provider_preset_custom"),
                            style = TextStyle(color = palette.text, fontSize = TextSize.body),
                        )
                        Image(XnotesIcons.chevronDown, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.secondary))
                    }

                    AiTextFieldBox(
                        label = text("ai_provider_name"),
                        value = provider.name,
                        onValueChange = { provider = provider.copy(name = it.take(60)) },
                        placeholder = text("ai_provider_name_hint"),
                        palette = palette,
                    )
                    AiTextFieldBox(
                        label = text("ai_base_url"),
                        value = provider.baseUrl,
                        onValueChange = { changeServer(provider.copy(baseUrl = it)) },
                        placeholder = "https://api.openai.com/v1",
                        palette = palette,
                    )
                    AiTextFieldBox(
                        label = text("ai_api_key"),
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        placeholder = text("ai_api_key_hint"),
                        palette = palette,
                        secret = !showKey,
                        trailing = {
                            AiActionButton(
                                label = text(if (showKey) "ai_hide_key" else "ai_show_key"),
                                palette = palette,
                                outlined = false,
                            ) { showKey = !showKey }
                        },
                    )
                    BasicText(text("ai_protocol"), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                    AiSegmentedBar(
                        options = AiApiProtocol.entries.map { it.id to aiProtocolLabel(it) },
                        selected = provider.protocol.id,
                        palette = palette,
                        modifier = Modifier.fillMaxWidth(),
                    ) { id -> provider = provider.copy(protocol = AiApiProtocol.fromId(id)) }
                }

                // Chat models
                AiSettingsGroup(
                    title = text("ai_settings_models"),
                    note = fmt("ai_models_saved_count", provider.modelChoices.size, IosAiDefaults.MAX_MODELS),
                    palette = palette,
                ) {
                    if (provider.modelChoices.isEmpty()) {
                        BasicText(text("ai_models_empty"), style = TextStyle(color = palette.secondary, fontSize = TextSize.body))
                    } else {
                        Column {
                            provider.modelChoices.forEachIndexed { idx, modelName ->
                                if (idx > 0) AiDivider(palette)
                                val overridden = provider.modelOverrides[modelName]?.let { it.tokenField.isNotEmpty() || it.thinkingLevels != null } == true
                                AiModelListRow(
                                    name = modelName,
                                    customized = overridden,
                                    palette = palette,
                                    onConfigure = { configuringModel = modelName },
                                    onRemove = { setChatModels(provider.modelChoices - modelName) },
                                )
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        AiTextFieldBox(
                            label = "",
                            value = newModel,
                            onValueChange = { newModel = it },
                            placeholder = text("ai_models_add_hint"),
                            palette = palette,
                            modifier = Modifier.weight(1f),
                            onDone = ::addChatModel,
                        )
                        AiIconAction(
                            icon = XnotesIcons.plus,
                            label = text("ai_models_add"),
                            palette = palette,
                            enabled = newModel.isNotBlank(),
                            onClick = ::addChatModel,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        AiActionButton(
                            label = text(if (fetchCall != null) "ai_models_fetching" else "ai_models_fetch"),
                            palette = palette,
                            icon = XnotesIcons.download,
                            enabled = fetchCall == null && provider.baseUrl.isNotBlank(),
                        ) {
                            fetchError = ""
                            val clean = buildClean()
                            fetchCall = controller.fetchModels(clean, apiKey.trim()) { result ->
                                fetchCall = null
                                result
                                    .onSuccess { list -> fetchedModels = list }
                                    .onFailure { fetchError = it.message ?: text("ai_settings_invalid") }
                            }
                        }
                        AiActionButton(
                            label = text(if (controller.testing) "ai_testing" else "ai_test_connection"),
                            palette = palette,
                            enabled = !controller.testing && provider.baseUrl.isNotBlank() && provider.modelChoices.isNotEmpty(),
                        ) {
                            controller.testConnection(buildClean(), apiKey.trim())
                        }
                    }
                    if (fetchError.isNotEmpty()) {
                        BasicText(fetchError, style = TextStyle(color = palette.text, fontSize = TextSize.label))
                    }
                    controller.testMessage?.let { msg ->
                        BasicText(msg, style = TextStyle(color = palette.text, fontSize = TextSize.label))
                    }
                }

                // Image models
                AiSettingsGroup(
                    title = text("ai_models_image"),
                    note = fmt("ai_models_saved_count", provider.imageChoices.size, IosAiDefaults.MAX_MODELS),
                    palette = palette,
                ) {
                    if (provider.imageChoices.isEmpty()) {
                        BasicText(text("ai_models_image_empty"), style = TextStyle(color = palette.secondary, fontSize = TextSize.body))
                    } else {
                        Column {
                            provider.imageChoices.forEachIndexed { idx, imgModel ->
                                if (idx > 0) AiDivider(palette)
                                AiModelListRow(
                                    name = imgModel,
                                    customized = false,
                                    palette = palette,
                                    onConfigure = null,
                                    onRemove = { setImageModels(provider.imageChoices - imgModel) },
                                )
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        AiTextFieldBox(
                            label = "",
                            value = newImage,
                            onValueChange = { newImage = it },
                            placeholder = text("ai_image_model_hint"),
                            palette = palette,
                            modifier = Modifier.weight(1f),
                            onDone = ::addImageModel,
                        )
                        AiIconAction(
                            icon = XnotesIcons.plus,
                            label = text("ai_models_image_add"),
                            palette = palette,
                            enabled = newImage.isNotBlank(),
                            onClick = ::addImageModel,
                        )
                    }
                }

                // Thinking configuration
                AiSettingsGroup(title = text("ai_settings_thinking"), palette = palette) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .clip(RoundedCornerShape(Space.s8))
                            .clickable(role = Role.Button) { formatPickerOpen = true }
                            .padding(horizontal = Space.s4),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        Column(Modifier.weight(1f)) {
                            BasicText(text("ai_thinking_format"), style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
                            BasicText(text("ai_thinking_format_note"), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                        }
                        BasicText(
                            aiThinkingFormatShortLabel(provider.thinkingFormat),
                            Modifier.widthIn(max = 200.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = palette.text, fontSize = TextSize.body),
                        )
                        Image(XnotesIcons.chevronDown, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.secondary))
                    }
                    AiDivider(palette)
                    AiThinkingLevelsSection(
                        levels = provider.thinkingLevels,
                        defaultLevels = IosAiThinking.defaultLevels(provider.thinkingFormat, provider.baseUrl),
                        palette = palette,
                        onChange = { provider = provider.copy(thinkingLevels = it) },
                    )
                }

                // Delete provider with inline confirmation
                if (!isNew) {
                    if (confirmDelete) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                            BasicText(
                                text("ai_provider_delete_confirm"),
                                style = TextStyle(color = palette.text, fontSize = TextSize.body),
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AiActionButton(text("cancel"), palette) { confirmDelete = false }
                                AiActionButton(text("ai_provider_delete_do"), palette, primary = true, onClick = onDelete)
                            }
                        }
                    } else {
                        AiActionButton(text("ai_provider_delete"), palette, icon = XnotesIcons.trash) {
                            confirmDelete = true
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiModelListRow(
    name: String,
    customized: Boolean,
    palette: ToolbarPalette,
    onConfigure: (() -> Unit)?,
    onRemove: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .padding(start = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s4),
    ) {
        BasicText(
            name,
            Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge),
        )
        if (customized) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(palette.fill)
                    .border(MenuSize.hairline, palette.border, CircleShape)
                    .padding(horizontal = Space.s8, vertical = Space.s2),
            ) {
                BasicText(text("ai_model_override_badge"), style = TextStyle(color = palette.secondary, fontSize = TextSize.caption))
            }
        }
        if (onConfigure != null) {
            AiIconAction(XnotesIcons.sliders, text("ai_model_override"), palette, onClick = onConfigure)
        }
        AiIconAction(XnotesIcons.close, fmt("ai_model_remove", name), palette, onClick = onRemove)
    }
}

// --- Thinking Levels Editor & Per-Model Override Dialog ------------------------------------

@Composable
private fun AiThinkingLevelsSection(
    levels: Map<String, String>?,
    defaultLevels: Map<String, String>,
    palette: ToolbarPalette,
    onChange: (Map<String, String>?) -> Unit,
) {
    val effective = levels ?: defaultLevels
    var editing by remember { mutableStateOf<Pair<String?, String>?>(null) }

    editing?.let { (existingKey, initialPayload) ->
        AiThinkingLevelEditDialog(
            existingKey = existingKey,
            existingKeys = effective.keys,
            initialPayload = initialPayload,
            palette = palette,
            onDismiss = { editing = null },
            onSave = { levelName, payload ->
                val next = LinkedHashMap<String, String>()
                if (existingKey != null && existingKey != levelName) {
                    for ((k, v) in effective) {
                        if (k == existingKey) next[levelName] = payload else next[k] = v
                    }
                } else {
                    next.putAll(effective)
                    next[levelName] = payload
                }
                onChange(next)
                editing = null
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        BasicText(text("ai_thinking_levels_title"), style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
        BasicText(text("ai_thinking_levels_note"), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
        if (effective.isEmpty()) {
            BasicText(text("ai_thinking_levels_empty"), style = TextStyle(color = palette.secondary, fontSize = TextSize.body))
        } else {
            val shape = RoundedCornerShape(Space.s8)
            Column(Modifier.fillMaxWidth().clip(shape).border(MenuSize.hairline, palette.border, shape)) {
                effective.entries.forEachIndexed { idx, (level, payload) ->
                    if (idx > 0) AiDivider(palette)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .clickable(role = Role.Button) { editing = level to payload }
                            .padding(start = Space.s12, end = Space.s4, top = Space.s6, bottom = Space.s6),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s6),
                    ) {
                        Column(Modifier.weight(1f)) {
                            val label = aiEffortLabel(level)
                            BasicText(
                                if (label == level) level else "$label ($level)",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.text, fontSize = TextSize.body, fontWeight = FontWeight.Medium),
                            )
                            BasicText(
                                payload,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.secondary, fontSize = TextSize.caption, fontFamily = FontFamily.Monospace),
                            )
                        }
                        AiIconAction(XnotesIcons.edit, text("ai_thinking_level_edit"), palette) {
                            editing = level to payload
                        }
                        AiIconAction(XnotesIcons.close, fmt("ai_model_remove", level), palette) {
                            val next = LinkedHashMap(effective)
                            next.remove(level)
                            onChange(next)
                        }
                    }
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
            verticalArrangement = Arrangement.spacedBy(Space.s4),
        ) {
            AiActionButton(
                label = text("ai_thinking_level_add"),
                palette = palette,
                icon = XnotesIcons.plus,
                enabled = effective.size < IosAiThinking.MAX_CUSTOM_LEVELS,
            ) {
                editing = null to """{"reasoning_effort": "high"}"""
            }
            if (levels != null) {
                AiActionButton(text("ai_thinking_level_reset"), palette, icon = XnotesIcons.restore) {
                    onChange(null)
                }
            }
        }
    }
}

@Composable
private fun AiThinkingLevelEditDialog(
    existingKey: String?,
    existingKeys: Set<String>,
    initialPayload: String,
    palette: ToolbarPalette,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    var name by remember { mutableStateOf(existingKey.orEmpty()) }
    var payload by remember { mutableStateOf(initialPayload) }
    var error by remember { mutableStateOf("") }

    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Column(
            Modifier
                .widthIn(min = 320.dp, max = 460.dp)
                .clip(shape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s20),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(
                text(if (existingKey == null) "ai_thinking_level_add" else "ai_thinking_level_edit"),
                style = TextStyle(color = palette.text, fontSize = TextSize.heading, fontWeight = FontWeight.SemiBold),
            )
            if (error.isNotEmpty()) AiBannerBox(error, palette)
            AiTextFieldBox(
                label = text("ai_thinking_level_name"),
                value = name,
                onValueChange = { name = it.take(40); error = "" },
                placeholder = text("ai_thinking_level_name_hint"),
                palette = palette,
            )
            AiTextFieldBox(
                label = text("ai_thinking_level_payload"),
                value = payload,
                onValueChange = { payload = it; error = "" },
                placeholder = text("ai_thinking_level_payload_hint"),
                palette = palette,
                singleLine = false,
                minHeight = 96.dp,
                mono = true,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End)) {
                AiActionButton(text("cancel"), palette, onClick = onDismiss)
                AiActionButton(text("ai_provider_done"), palette, primary = true) {
                    val cleanName = name.trim()
                    if (cleanName.isEmpty() || !IosAiThinking.isValidLevelName(cleanName)) {
                        error = text("ai_thinking_level_name_invalid")
                    } else if (cleanName != existingKey && cleanName in existingKeys) {
                        error = fmt("ai_thinking_level_duplicate", cleanName)
                    } else {
                        runCatching { IosAiThinking.normalizePayloadString(cleanName, payload) }
                            .onSuccess { normalized -> onSave(cleanName, normalized) }
                            .onFailure { error = it.message ?: text("ai_settings_invalid") }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiModelOverrideDialog(
    modelName: String,
    initial: AiModelOverride?,
    providerLevels: Map<String, String>,
    palette: ToolbarPalette,
    onDismiss: () -> Unit,
    onSave: (AiModelOverride?) -> Unit,
) {
    var tokenField by remember { mutableStateOf(initial?.tokenField.orEmpty()) }
    var customThinking by remember { mutableStateOf(initial?.thinkingLevels != null) }
    var levels by remember { mutableStateOf(initial?.thinkingLevels ?: LinkedHashMap(providerLevels)) }
    val tokenOptions = listOf(
        "" to text("ai_model_override_token_auto"),
        "max_tokens" to "max_tokens",
        "max_completion_tokens" to "max_completion_tokens",
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth(0.9f)
                .heightIn(max = 680.dp)
                .clip(shape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(MinTouchTarget + Space.s8)
                    .padding(horizontal = Space.s8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s4),
            ) {
                AiIconAction(XnotesIcons.close, text("cancel"), palette, onClick = onDismiss)
                BasicText(
                    fmt("ai_model_override_title", modelName),
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = palette.text, fontSize = TextSize.heading, fontWeight = FontWeight.Bold),
                )
                AiActionButton(text("ai_provider_done"), palette, primary = true) {
                    val result = if (tokenField.isEmpty() && !customThinking) null
                    else AiModelOverride(
                        tokenField = tokenField,
                        thinkingLevels = if (customThinking) LinkedHashMap(levels) else null,
                    )
                    onSave(result)
                }
            }
            AiDivider(palette)
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(Space.s16),
                verticalArrangement = Arrangement.spacedBy(Space.s16),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s2)) {
                    BasicText(text("ai_model_override_token_field"), style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
                    BasicText(text("ai_model_override_token_note"), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                }
                AiSegmentedBar(tokenOptions, tokenField, palette, Modifier.fillMaxWidth()) { tokenField = it }
                AiDivider(palette)
                AiSwitchRow(
                    title = text("ai_model_override_thinking_toggle"),
                    detail = text("ai_model_override_thinking_note"),
                    checked = customThinking,
                    palette = palette,
                ) { on ->
                    customThinking = on
                    if (on && initial?.thinkingLevels == null && levels.isEmpty()) {
                        levels = LinkedHashMap(providerLevels)
                    }
                }
                if (customThinking) {
                    AiThinkingLevelsSection(
                        levels = levels,
                        defaultLevels = providerLevels,
                        palette = palette,
                    ) { next ->
                        if (next == null) {
                            customThinking = false
                            levels = LinkedHashMap(providerLevels)
                        } else {
                            levels = LinkedHashMap(next)
                        }
                    }
                }
                if (tokenField.isNotEmpty() || customThinking) {
                    AiActionButton(text("ai_model_override_clear"), palette, icon = XnotesIcons.restore) {
                        onSave(null)
                    }
                }
            }
        }
    }
}

// --- Fetched Models Picker Dialog (matching Android AskAi.kt AiModelPicker) ----------------

@Composable
private fun AiModelPickerDialog(
    available: List<String>,
    chatModels: List<String>,
    imageModels: List<String>,
    palette: ToolbarPalette,
    onToggle: (String, Boolean) -> Boolean,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var showOther by remember { mutableStateOf(false) }
    val filtered = remember(available, query) {
        val q = query.trim()
        if (q.isEmpty()) available else available.filter { it.contains(q, ignoreCase = true) }
    }
    val byKind = remember(filtered) { filtered.groupBy(IosAiModelKinds::kind) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth(0.9f)
                .heightIn(max = 620.dp)
                .clip(shape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text("ai_models_fetched_title"),
                    Modifier.weight(1f).semantics { heading() },
                    style = TextStyle(color = palette.text, fontSize = TextSize.heading, fontWeight = FontWeight.SemiBold),
                )
                AiActionButton(text("ai_provider_done"), palette, primary = true, onClick = onDismiss)
            }
            AiTextFieldBox(
                label = "",
                value = query,
                onValueChange = { query = it },
                placeholder = text("ai_models_filter"),
                palette = palette,
            )
            val foundSummary = if (filtered.size == 1) text("ai_provider_models_one") else fmt("ai_provider_models_count", filtered.size)
            val imgSummary = if (imageModels.isEmpty()) "" else " · " + if (imageModels.size == 1) text("ai_provider_image_one") else fmt("ai_provider_image_count", imageModels.size)
            BasicText(
                "$foundSummary · ${fmt("ai_models_saved_count", chatModels.size, IosAiDefaults.MAX_MODELS)}$imgSummary",
                style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
            )
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                fun section(kind: IosAiModelKinds.Kind, titleKey: String, isImage: Boolean, folded: Boolean = false) {
                    val list = byKind[kind].orEmpty()
                    if (list.isEmpty()) return
                    item(key = "hdr-$kind") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = MinTouchTarget)
                                .then(if (kind == IosAiModelKinds.Kind.OTHER) Modifier.clickable(role = Role.Button) { showOther = !showOther } else Modifier)
                                .padding(horizontal = Space.s4),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                "${text(titleKey)} · ${list.size}",
                                Modifier.weight(1f),
                                style = TextStyle(color = palette.secondary, fontSize = TextSize.label, fontWeight = FontWeight.Medium),
                            )
                            if (kind == IosAiModelKinds.Kind.OTHER) {
                                Image(
                                    if (showOther) XnotesIcons.chevronUp else XnotesIcons.chevronDown,
                                    null,
                                    Modifier.size(16.dp),
                                    colorFilter = ColorFilter.tint(palette.secondary),
                                )
                            }
                        }
                    }
                    if (folded) return
                    items(list.size, key = { "$kind/${list[it]}" }) { idx ->
                        val id = list[idx]
                        val checked = id in (if (isImage) imageModels else chatModels)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = MinTouchTarget)
                                .clip(RoundedCornerShape(Space.s8))
                                .toggleable(checked, role = Role.Checkbox) { onToggle(id, isImage) }
                                .padding(horizontal = Space.s8),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.s12),
                        ) {
                            Box(
                                Modifier
                                    .size(20.dp)
                                    .clip(RoundedCornerShape(Space.s4))
                                    .background(if (checked) palette.selectionBackground else Color.Transparent)
                                    .border(MenuSize.hairline, if (checked) palette.selectionBackground else palette.border, RoundedCornerShape(Space.s4)),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (checked) {
                                    Image(XnotesIcons.check, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(palette.selectionForeground))
                                }
                            }
                            BasicText(
                                id,
                                Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.text, fontSize = TextSize.body),
                            )
                        }
                    }
                }
                section(IosAiModelKinds.Kind.CHAT, "ai_settings_models", isImage = false)
                section(IosAiModelKinds.Kind.IMAGE, "ai_models_image", isImage = true)
                section(IosAiModelKinds.Kind.OTHER, "ai_models_other", isImage = false, folded = !showOther)
            }
        }
    }
}

// --- Simple monochrome Choice & Confirmation Dialogs ---------------------------------------

@Composable
internal fun AiChoiceDialog(
    title: String,
    palette: ToolbarPalette,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Column(
            Modifier
                .widthIn(min = 300.dp, max = 440.dp)
                .heightIn(max = 520.dp)
                .clip(shape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    title,
                    Modifier.weight(1f).semantics { heading() },
                    style = TextStyle(color = palette.text, fontSize = TextSize.title, fontWeight = FontWeight.SemiBold),
                )
                AiIconAction(XnotesIcons.close, text("close"), palette, onClick = onDismiss)
            }
            AiDivider(palette)
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                content = content,
            )
        }
    }
}

@Composable
internal fun AiSelectListRow(
    label: String,
    chosen: Boolean,
    palette: ToolbarPalette,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .clip(shape)
            .background(if (chosen) palette.selectionBackground else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = chosen }
            .padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s8),
    ) {
        BasicText(
            label,
            Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = if (chosen) palette.selectionForeground else palette.text,
                fontSize = TextSize.bodyLarge,
                fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal,
            ),
        )
        if (chosen) {
            Image(XnotesIcons.check, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.selectionForeground))
        }
    }
}

@Composable
private fun AiConfirmDialog(
    title: String,
    body: String,
    palette: ToolbarPalette,
    onDismiss: () -> Unit,
    actions: @Composable FlowRowScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Column(
            Modifier
                .widthIn(min = 300.dp, max = 460.dp)
                .clip(shape)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s20),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(title, style = TextStyle(color = palette.text, fontSize = TextSize.heading, fontWeight = FontWeight.SemiBold))
            BasicText(body, style = TextStyle(color = palette.secondary, fontSize = TextSize.body))
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(Space.s4),
                content = actions,
            )
        }
    }
}
