package com.xnotes.iosapp

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.model.Rgba
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.roundToInt

/*
 * The pieces of the panel the gear opens: a front page of what is reached for while writing, and rows
 * that slide into pages of their own. The note's and the canvas's panels are both built from these.
 */

internal val LocalPanelPalette = staticCompositionLocalOf { ToolbarPalette.forTheme(false) }

private val panelPalette @Composable get() = LocalPanelPalette.current
private val ToolbarPalette.dark get() = menu == Color.Black
private val card = RoundedCornerShape(12.dp)
private val control = RoundedCornerShape(Space.s8)

@Composable
internal fun SettingsButton(editor: InkEditor, palette: ToolbarPalette) {
    // Pinned, the panel lets the pages be used and only the gear closes it.
    var pinned by remember { mutableStateOf(false) }
    val open = editor.popup == ToolPopup.SETTINGS
    fun close() { editor.popup = null; pinned = false }
    val bar = LocalBar.current
    GlidePiece("gear", ghost = { ToolbarIconGhost(ToolbarButton.SETTINGS.icon, palette, bar, chosen = open, enabled = !editor.active) }) {
        Box {
            ToolbarIcon(ToolbarButton.SETTINGS, palette, chosen = open, enabled = !editor.active) {
                if (open) close() else editor.popup = ToolPopup.SETTINGS
            }
            if (open) {
                val shape = RoundedCornerShape(16.dp)
                Popup(
                    popupPositionProvider = rememberBesideBar(),
                    onDismissRequest = { if (!pinned) close() },
                    properties = PopupProperties(focusable = !pinned, dismissOnClickOutside = !pinned),
                ) {
                    CompositionLocalProvider(LocalPanelPalette provides palette) {
                        Column(
                            Modifier.width(PANEL_WIDTH).heightIn(max = 680.dp).clip(shape).background(palette.menu)
                                .border(MenuSize.hairline, palette.border, shape)
                                .verticalScroll(rememberScrollState()).padding(Space.s12),
                        ) {
                            if (editor.session.canvas != null) CanvasSettings(editor, ::close)
                            else NoteSettings(editor, { pinned = it }, ::close)
                        }
                    }
                }
            }
        }
    }
}

private val PANEL_WIDTH = 380.dp
private const val PAGE_MS = 220

/** Shows [page]; a deeper one slides in from the end, and going back slides it out again. */
@Composable
internal fun <P> PanelPages(page: P, depth: (P) -> Int, content: @Composable ColumnScope.(P) -> Unit) {
    AnimatedContent(
        targetState = page,
        transitionSpec = {
            val dir = if (depth(targetState) >= depth(initialState)) 1 else -1
            (slideInHorizontally(tween(PAGE_MS)) { dir * it / 6 } + fadeIn(tween(PAGE_MS))) togetherWith
                (slideOutHorizontally(tween(PAGE_MS)) { -dir * it / 6 } + fadeOut(tween(PAGE_MS / 2))) using
                SizeTransform { _, _ -> tween(PAGE_MS) }
        },
        label = "settingsPage",
    ) { shown -> Column(Modifier.fillMaxWidth()) { content(shown) } }
}

@Composable
internal fun PanelText(
    value: String, modifier: Modifier = Modifier, color: Color = panelPalette.text,
    size: androidx.compose.ui.unit.TextUnit = TextSize.bodyLarge, weight: FontWeight? = null, align: TextAlign = TextAlign.Unspecified, lines: Int = 1,
) = BasicText(value, modifier, maxLines = lines, overflow = TextOverflow.Ellipsis,
    style = TextStyle(color = color, fontSize = size, fontWeight = weight, textAlign = align))

@Composable
private fun PanelIcon(icon: ImageVector, tint: Color, width: Dp, height: Dp = width) =
    Image(icon, null, Modifier.size(width, height), colorFilter = ColorFilter.tint(tint))

/** A block of related controls: a card in dark, flat on the white sheet in light. */
@Composable
internal fun PanelCard(padding: PaddingValues = PaddingValues(Space.s12), content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(card).then(if (panelPalette.dark) Modifier.background(panelPalette.fill) else Modifier).padding(padding), content = content)

/** Between the front page's groups; light, whose cards are flat, rules a hairline across it. */
@Composable
internal fun PanelGap() = Box(Modifier.fillMaxWidth().height(Space.s8), contentAlignment = Alignment.Center) {
    if (!panelPalette.dark) CardDivider(Space.s4)
}

@Composable
internal fun CardDivider(start: Dp = Space.s16) =
    Spacer(Modifier.fillMaxWidth().padding(start = start).height(MenuSize.hairline).background(panelPalette.border))

@Composable
internal fun PanelHeader(title: String, back: () -> Unit, reset: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(bottom = Space.s12), verticalAlignment = Alignment.CenterVertically) {
        RoundButton(XnotesIcons.prev, text("back"), onClick = back)
        PanelText(text(title), Modifier.weight(1f).padding(horizontal = Space.s12).semantics { heading() }, size = TextSize.title, weight = FontWeight.Medium)
        if (reset != null) PanelChip(text("reset"), onClick = reset)
    }
}

@Composable
internal fun PanelCaption(caption: String, end: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Space.s4).padding(bottom = Space.s6).heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        PanelText(caption, Modifier.weight(1f), panelPalette.secondary, TextSize.label, FontWeight.Medium)
        end?.invoke()
    }
}

@Composable
internal fun RoundButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(panelPalette.raised)
            .clickable(enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { PanelIcon(icon, if (enabled) panelPalette.text else panelPalette.disabled, 20.dp) }
}

@Composable
internal fun PanelChip(label: String, chosen: Boolean? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val p = panelPalette
    Box(
        Modifier.height(MinTouchTarget).clickable(enabled, role = Role.Button, onClick = onClick)
            .semantics { if (chosen != null) selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.height(32.dp).clip(control).background(if (chosen == true) p.selectionBackground else Color.Transparent)
                .border(MenuSize.hairline, if (chosen == true) p.text else p.border, control).padding(horizontal = Space.s12),
            contentAlignment = Alignment.Center,
        ) { PanelText(label, color = if (!enabled) p.disabled else if (chosen == true) p.selectionForeground else p.text, size = TextSize.label, weight = FontWeight.Medium) }
    }
}

/** Equal segments in a sunken track, the chosen one filled. */
@Composable
internal fun PanelSegmented(options: List<String>, chosen: Int, onPick: (Int) -> Unit) {
    val p = panelPalette
    Row(Modifier.fillMaxWidth().height(MinTouchTarget).clip(control).background(p.strip).border(MenuSize.hairline, p.border, control).padding(Space.s4)) {
        options.forEachIndexed { index, label ->
            val on = index == chosen
            Box(
                Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(Space.s6)).background(if (on) p.selectionBackground else Color.Transparent)
                    .selectable(on, role = Role.Tab) { onPick(index) }.padding(horizontal = Space.s6),
                contentAlignment = Alignment.Center,
            ) { PanelText(label, color = if (on) p.selectionForeground else p.secondary, size = TextSize.body, weight = if (on) FontWeight.Medium else null) }
        }
    }
}

@Composable
internal fun PanelSwitch(label: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val p = panelPalette
    Row(
        Modifier.fillMaxWidth().height(52.dp).toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PanelText(label, Modifier.weight(1f), if (enabled) p.text else p.disabled)
        Box(
            Modifier.size(MenuSize.switchWidth, MenuSize.switchHeight).clip(CircleShape).background(if (on) p.text else p.fill)
                .border(MenuSize.hairline, if (on) p.text else p.border, CircleShape).padding(3.dp),
            contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
        ) { Spacer(Modifier.size(MenuSize.knob).clip(CircleShape).background(if (on) p.menu else if (enabled) p.secondary else p.disabled)) }
    }
}

/** A slider named by its caption. With [held], the change lands once, when the finger lifts. */
@Composable
internal fun PanelSlider(
    label: String, value: Int, range: IntRange, show: (Int) -> String, enabled: Boolean = true, held: Boolean = false,
    moving: (Int?) -> Unit = {}, onChange: (Int) -> Unit,
) {
    val p = panelPalette
    var at by remember { mutableStateOf<Int?>(null) }
    val shown = at ?: value
    val span = range.last - range.first
    fun value(fraction: Float) = (range.first + fraction * span).roundToInt().coerceIn(range)
    PanelCaption(label) { PanelText(show(shown), size = TextSize.body, weight = FontWeight.Medium) }
    ElasticSliderTrack(
        fraction = (shown - range.first) / span.toFloat(),
        trackColor = p.raised, activeColor = if (enabled) p.text else p.disabled, thumbColor = if (enabled) p.text else p.disabled,
        contentDesc = label, stateDesc = show(shown),
        rangeInfo = ProgressBarRangeInfo(shown.toFloat(), range.first.toFloat()..range.last.toFloat(), (span - 1).coerceAtLeast(0)),
        onSetProgress = { onChange(it.roundToInt().coerceIn(range)); true },
        onDragFraction = { if (held) { at = value(it); moving(at) } else onChange(value(it)) },
        onCommitFraction = { if (held) { onChange(value(it)); at = null; moving(null) } },
        enabled = enabled, modifier = Modifier.fillMaxWidth(),
    )
}

/** A front-page row that opens a page: a small picture, its name, and how it is set now. */
@Composable
internal fun NavRow(title: String, state: String, onClick: () -> Unit, picture: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(64.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s16),
    ) {
        Box(Modifier.size(32.dp, 42.dp), contentAlignment = Alignment.Center) { picture() }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s4)) {
            PanelText(title, weight = FontWeight.Medium)
            PanelText(state, color = panelPalette.secondary, size = TextSize.label)
        }
        PanelIcon(XnotesIcons.chevronRight, panelPalette.secondary, 18.dp)
    }
}

/** A toggle on the front page: its icon, name and state. */
@Composable
internal fun RowScope.QuickTile(icon: ImageVector, name: String, on: Boolean, state: String = text(if (on) "on" else "off"), enabled: Boolean = true, onClick: () -> Unit) {
    val p = panelPalette
    val ink = if (!enabled) p.disabled else if (on) p.selectionForeground else p.text
    Column(
        Modifier.weight(1f).height(92.dp).clip(card).background(if (on) p.selectionBackground else if (p.dark) p.fill else p.strip)
            .toggleable(on, enabled = enabled, role = Role.Switch) { onClick() }.padding(start = Space.s12, top = Space.s12, end = Space.s4, bottom = Space.s12),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        PanelIcon(icon, ink, 22.dp)
        Column(verticalArrangement = Arrangement.spacedBy(Space.s2)) {
            PanelText(name, color = ink, size = TextSize.label, weight = FontWeight.Medium)
            PanelText(state, color = if (on) ink else p.secondary, size = TextSize.caption)
        }
    }
}

@Composable
internal fun RowScope.HideTabsTile(window: WindowWorkspace) =
    QuickTile(XnotesIcons.tabs, text("hide_tabs"), window.tabs.hidden) { if (window.canResize) window.tabs.toggleHidden() }

/** Out, the percentage, in, and the lock beside them. */
@Composable
internal fun ZoomRow(editor: InkEditor) {
    val p = panelPalette
    val locked = editor.zoomLocked
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        Row(Modifier.weight(1f).height(MinTouchTarget).clip(control).background(p.strip).border(MenuSize.hairline, p.border, control), verticalAlignment = Alignment.CenterVertically) {
            @Composable fun Step(icon: ImageVector, label: String, factor: Double) = Box(
                Modifier.width(54.dp).fillMaxHeight().clickable(!locked, role = Role.Button) { editor.viewport?.zoomBy(factor) }
                    .semantics { contentDescription = label }, contentAlignment = Alignment.Center,
            ) { PanelIcon(icon, if (locked) p.disabled else p.text, 20.dp) }
            Step(XnotesIcons.minus, text("zoom_out"), 1 / EditorViewport.ZOOM_STEP)
            Spacer(Modifier.width(MenuSize.hairline).height(ToolbarSize.rule).background(p.border))
            PanelText("${editor.zoomPercent}%", Modifier.weight(1f), size = TextSize.title, weight = FontWeight.Medium, align = TextAlign.Center)
            Spacer(Modifier.width(MenuSize.hairline).height(ToolbarSize.rule).background(p.border))
            Step(XnotesIcons.plus, text("zoom_in"), EditorViewport.ZOOM_STEP)
        }
        Box(
            Modifier.size(MinTouchTarget).clip(control).background(if (locked) p.selectionBackground else p.strip)
                .border(MenuSize.hairline, p.border, control)
                .toggleable(locked, role = Role.Switch) { editor.zoomLocked = it }
                .semantics { contentDescription = text("lock_zoom") },
            contentAlignment = Alignment.Center,
        ) { PanelIcon(if (locked) XnotesIcons.lock else XnotesIcons.unlock, if (locked) p.selectionForeground else p.text, 20.dp) }
    }
}

@Composable
internal fun FitTile(label: String, icon: ImageVector, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val p = panelPalette
    val ink = if (enabled) p.text else p.disabled
    Column(
        modifier.height(62.dp).clip(control).background(p.raised).clickable(enabled, role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.s6, Alignment.CenterVertically),
    ) {
        PanelIcon(icon, ink, 28.dp, 24.dp)
        PanelText(label, color = ink, size = TextSize.label)
    }
}

internal val PAPERS = listOf(Rgba(255, 255, 255), Rgba(251, 248, 239), Rgba(244, 244, 242), Rgba(30, 30, 30), Rgba(0, 0, 0))

/** A "no choice of its own" chip, then the [colors]; they wrap rather than squeeze. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColorChoices(colors: List<Rgba>, chosen: Rgba?, none: String?, onPick: (Rgba?) -> Unit) {
    val p = panelPalette
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s4), itemVerticalAlignment = Alignment.CenterVertically) {
        if (none != null) PanelChip(none, chosen == null) { onPick(null) }
        colors.forEachIndexed { index, color ->
            val on = chosen != null && chosen.r == color.r && chosen.g == color.g && chosen.b == color.b
            Box(
                Modifier.size(MinTouchTarget).clickable(role = Role.Button) { onPick(color) }
                    .semantics { contentDescription = text("ink_color") + " ${index + 1}"; selected = on },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(30.dp).then(if (on) Modifier.border(ToolbarSize.swatchRing, p.text, CircleShape) else Modifier).padding(Space.s4)
                    .clip(CircleShape).background(Color(color.r, color.g, color.b)).border(MenuSize.hairline, p.border, CircleShape))
            }
        }
    }
}
