package com.xnotes.iosapp

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolbarItem
import com.xnotes.iosapp.ui.icons.StrokeIcons
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize

internal enum class ToolbarButton(val labelKey: String, val icon: ImageVector, val tool: Tool? = null) {
    BACK("back", XnotesIcons.prev),
    PAGES("side_panel", XnotesIcons.sidebar),
    LAYERS("layers", XnotesIcons.layers),
    // Writing group (aligned with Android ToolbarLayout)
    PEN(Tool.PEN, StrokeIcons.regular),
    HIGHLIGHTER(Tool.HIGHLIGHTER, StrokeIcons.highlighter),
    ERASER(Tool.ERASER, XnotesIcons.eraser),
    // Navigation, selection & capture group
    PAN(Tool.PAN, XnotesIcons.pan),
    SELECT(Tool.SELECT, XnotesIcons.select),
    LASSO(Tool.LASSO, XnotesIcons.lasso),
    INSERT_SPACE(Tool.INSERT_SPACE, XnotesIcons.insertSpace),
    SCREENSHOT(Tool.SCREENSHOT, XnotesIcons.scissors),
    // Shapes, tape, mind map & text group
    TAPE(Tool.TAPE, XnotesIcons.tape),
    SHAPE(Tool.SHAPE, XnotesIcons.shape),
    RULER("ruler", XnotesIcons.ruler),
    WAND("tool_wand", XnotesIcons.magicWand),
    MAP(Tool.MAP, XnotesIcons.mindMap),
    TEXT(Tool.TEXT, XnotesIcons.text),
    TEXT_BOX(Tool.TEXT_BOX, XnotesIcons.textBox),
    MARKUP(Tool.MARKUP, XnotesIcons.markup),
    // Insert menu (paperclip, as on Android)
    IMAGE("insert", XnotesIcons.paperclip, Tool.IMAGE),
    // History & utility buttons
    UNDO("undo", XnotesIcons.undo),
    REDO("redo", XnotesIcons.redo),
    SEARCH("search_in_doc", XnotesIcons.search),
    AI("ai_label", XnotesIcons.ai),
    DELETE("selection_delete", XnotesIcons.trash),
    CUT("selection_cut", XnotesIcons.cut),
    COPY("selection_copy", XnotesIcons.copy),
    PASTE("selection_paste", XnotesIcons.paste),
    DUPLICATE("selection_duplicate", XnotesIcons.duplicate),
    CROP("crop_image", XnotesIcons.crop),
    PLAY_AUDIO("audio_play", XnotesIcons.play),
    PAUSE_AUDIO("audio_pause", XnotesIcons.pause),
    EDIT_TEXT("edit_text", XnotesIcons.edit),
    BOX_STYLE("box_style", XnotesIcons.palette),
    ARRANGE("arrange", XnotesIcons.front),
    MORE("more", XnotesIcons.more),
    UNLOCK("unlock", XnotesIcons.unlock),
    HEADING("text_heading", XnotesIcons.heading),
    BOLD("text_bold", XnotesIcons.bold),
    ITALIC("text_italic", XnotesIcons.italic),
    UNDERLINE("underline", XnotesIcons.underline),
    STRIKE("strikethrough", XnotesIcons.strikethrough),
    LIST("text_list", XnotesIcons.listBullet),
    LIST_ORDERED("text_ordered_list", XnotesIcons.listOrdered),
    LIST_CHECK("text_checklist", XnotesIcons.checkboxItem),
    CODE("code_block", XnotesIcons.code),
    EQUATION("equation", XnotesIcons.equation),
    TABLE("text_table", XnotesIcons.table),
    ALIGN("alignment", XnotesIcons.alignLeft),
    INDENT("indent", XnotesIcons.indentIncrease),
    OUTDENT("outdent", XnotesIcons.indentDecrease),
    SETTINGS("settings", XnotesIcons.settings);

    constructor(tool: Tool, icon: ImageVector) : this(tool.id, icon, tool)
}

@Composable
internal fun EditorToolbar(
    filename: String,
    editor: InkEditor,
    dark: Boolean,
    titleStyle: TextStyle,
    backToMap: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
    back: () -> Unit,
) {
    // In reading mode on paged notes/PDFs, the full-width bar hides so ReadingIslandsOverlay floats over the page.
    if (editor.readingMode && editor.session.note != null) return
    val palette = ToolbarPalette.forTheme(dark)
    val bar = LocalBar.current
    val layout = AppPreferences.run { if (editor.session.canvas != null) canvasToolbar else noteToolbar }
    val sections = layout.sections.map { s -> s.visibleEntries.mapNotNull { e -> e.item.takeIf { it.shownFor(editor) } } }.filter { it.isNotEmpty() }
    BarLine(
        hug = AppPreferences.toolbarLook.floating,
        leading = {
            GlideIcon(ToolbarButton.BACK, "back", palette, onClick = back)
            if (backToMap != null) GlidePiece("back-to-map", ghost = { BackToMapPill(null, palette, titleStyle) {} }) {
                BackToMapPill(editor, palette, titleStyle, backToMap)
            }
            if (filename.isNotEmpty() && !bar.vertical) GlidePiece("title") {
                BasicText(
                    filename, Modifier.widthIn(max = ToolbarSize.maxFilename).padding(end = Space.s8),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = titleStyle,
                )
            }
            LeadingSeparator(palette)
        },
        trailing = trailing,
    ) {
        if (!editor.readOnly || editor.session.note != null) PanelActions(editor, palette)
        if (editor.readOnly) {
            if (!bar.vertical) BasicText(
                text("read_only_other_pane"), Modifier.padding(horizontal = Space.s12),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = titleStyle.copy(color = palette.secondary),
            )
        } else sections.forEachIndexed { si, section ->
            GlidePiece("sep-$si", ghost = { ToolbarSeparator(palette) }) { ToolbarSeparator(palette) }
            section.forEach { ToolbarTool(it, editor, palette, dark) }
        }
        GlidePiece("sep-end", ghost = { ToolbarSeparator(palette) }) { ToolbarSeparator(palette) }
        if (editor.session.note != null) GlideIcon(
            ToolbarButton.SEARCH, "search", palette, chosen = editor.search.open, enabled = !editor.active,
        ) {
            if (editor.search.open) editor.search.close() else editor.search.show()
        }
        SettingsButton(editor, palette)
    }
}

private fun ToolbarItem.shownFor(editor: InkEditor): Boolean = this != ToolbarItem.MARKUP || editor.hasPdf

internal fun ToolbarButton.visibleFor(canvas: Boolean, hasPdf: Boolean): Boolean {
    val bar = if (canvas) IosPreferencesState.CANVAS_BAR else IosPreferencesState.NOTE_BAR
    val item = bar.firstOrNull { it.button == this } ?: return false
    return item != ToolbarItem.MARKUP || hasPdf
}

/** The button an item of the customisable bar draws; the ink swatches have none of their own. */
internal val ToolbarItem.button: ToolbarButton? get() = when (this) {
    ToolbarItem.UNDO -> ToolbarButton.UNDO
    ToolbarItem.REDO -> ToolbarButton.REDO
    ToolbarItem.AI -> ToolbarButton.AI
    ToolbarItem.RULER -> ToolbarButton.RULER
    ToolbarItem.WAND -> ToolbarButton.WAND
    else -> ToolbarButton.entries.firstOrNull { it.tool?.id == id }
}

@Composable
private fun ToolbarTool(item: ToolbarItem, editor: InkEditor, palette: ToolbarPalette, dark: Boolean) {
    when (item) {
        ToolbarItem.COLORS -> InkSwatches(editor, palette, dark)
        ToolbarItem.UNDO -> GlideIcon(ToolbarButton.UNDO, item.id, palette, enabled = !editor.active && editor.canUndo) { editor.replay(true) }
        ToolbarItem.REDO -> GlideIcon(ToolbarButton.REDO, item.id, palette, enabled = !editor.active && editor.canRedo) { editor.replay(false) }
        ToolbarItem.AI -> GlideIcon(ToolbarButton.AI, item.id, palette, chosen = editor.aiOpen, enabled = !editor.active) { editor.showAi(!editor.aiOpen) }
        ToolbarItem.RULER -> {
            val focused = LocalWorkspace.current?.let { it.focused.editor === editor } ?: true
            GlideIcon(ToolbarButton.RULER, item.id, palette, chosen = focused && editor.ruler.visible, enabled = !editor.active && editor.view.rotation == 0) {
                editor.popup = null
                editor.ruler.toggle()
            }
        }
        ToolbarItem.WAND -> {
            val focused = LocalWorkspace.current?.let { it.focused.editor === editor } ?: true
            GlideIcon(ToolbarButton.WAND, item.id, palette, chosen = focused && editor.wand, enabled = !editor.active, onClick = editor::toggleWand)
        }
        ToolbarItem.IMAGE -> {
            ToolButton(editor, ToolbarButton.IMAGE, palette)
            val recording = com.xnotes.iosapp.audio.Recording.session
            val playback = com.xnotes.iosapp.audio.Playback.session
            when {
                recording != null && recording.owner === editor.audio -> RecordingChip(recording, palette)
                playback != null && playback.owner === editor.audio -> PlaybackChip(playback, palette)
            }
        }
        else -> item.button?.let { ToolButton(editor, it, palette) }
    }
}

@Composable
internal fun ToolbarSeparator(palette: ToolbarPalette) {
    val bar = LocalBar.current
    Box(
        (if (bar.vertical) Modifier.padding(vertical = Space.s4).height(MenuSize.hairline).width(bar.rule)
        else Modifier.padding(horizontal = Space.s4).width(MenuSize.hairline).height(bar.rule)).background(palette.border),
    )
}

@Composable
private fun LeadingSeparator(palette: ToolbarPalette) {
    val bar = LocalBar.current
    Box(
        (if (bar.vertical) Modifier.padding(top = Space.s4).height(MenuSize.hairline).width(bar.rule)
        else Modifier.padding(start = Space.s4).width(MenuSize.hairline).height(bar.rule)).background(palette.border),
    )
}

@Composable
private fun BackToMapPill(editor: InkEditor?, palette: ToolbarPalette, titleStyle: TextStyle, backToMap: () -> Unit) {
    Box(
        Modifier.padding(end = Space.s8).height(MinTouchTarget)
            .clickable(enabled = editor?.active != true, role = Role.Button, onClick = backToMap),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(ToolbarSize.circle).clip(CircleShape)
                .background(palette.fill).border(MenuSize.hairline, palette.border, CircleShape)
                .padding(horizontal = Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s6),
        ) {
            Image(XnotesIcons.mindMap, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(palette.text))
            if (!LocalBar.current.vertical) BasicText(
                text("map2_back_to_map"),
                maxLines = 1,
                style = titleStyle.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium),
            )
        }
    }
}

/** Static, session-free drawing of a toolbar icon used while a leaving button fades out. */
@Composable
internal fun ToolbarIconGhost(
    icon: ImageVector,
    palette: ToolbarPalette,
    bar: Bar,
    chosen: Boolean = false,
    enabled: Boolean = true,
) {
    Box(Modifier.size(bar.button), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(bar.circle).drawBehind {
                if (chosen) drawCircle(palette.selectionBackground)
            },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                icon,
                contentDescription = null,
                modifier = Modifier.size(bar.icon),
                colorFilter = ColorFilter.tint(palette.tint(chosen, enabled)),
            )
        }
    }
}

@Composable
internal fun GlideIcon(
    button: ToolbarButton,
    key: String,
    palette: ToolbarPalette,
    chosen: Boolean? = null,
    enabled: Boolean = true,
    iconOverride: ImageVector? = null,
    onClick: () -> Unit,
) {
    val bar = LocalBar.current
    val icon = iconOverride ?: button.icon
    val isChosen = chosen == true
    GlidePiece(key, ghost = { ToolbarIconGhost(icon, palette, bar, isChosen, enabled) }) {
        ToolbarIcon(button, palette, chosen, enabled, iconOverride, onClick = onClick)
    }
}

@Composable
internal fun ToolbarIcon(
    button: ToolbarButton,
    palette: ToolbarPalette,
    chosen: Boolean? = null,
    enabled: Boolean = true,
    iconOverride: ImageVector? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    onClick: () -> Unit,
) {
    val label = text(button.labelKey)
    val bar = LocalBar.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.85f else 1f,
        spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium),
        label = "toolPress",
    )
    Box(
        Modifier.size(bar.button)
            .combinedClickable(interaction, indication = null, enabled = enabled, role = Role.Button, onLongClickLabel = longClickLabel, onLongClick = onLongClick, onClick = onClick)
            .semantics {
                contentDescription = label
                if (chosen != null) selected = chosen
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(bar.circle).drawBehind {
                if (chosen == true) drawCircle(palette.selectionBackground)
            },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                iconOverride ?: button.icon, contentDescription = null,
                modifier = Modifier.size(bar.icon).graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
                colorFilter = ColorFilter.tint(palette.tint(chosen == true, enabled)),
            )
        }
    }
}
