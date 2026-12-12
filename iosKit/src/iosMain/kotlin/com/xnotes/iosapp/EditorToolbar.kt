package com.xnotes.iosapp

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
    PAGES("pages", XnotesIcons.sidebar),
    CONTENTS("contents", XnotesIcons.contents),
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
    MAP(Tool.MAP, XnotesIcons.mindMap),
    TEXT(Tool.TEXT, XnotesIcons.text),
    TEXT_BOX(Tool.TEXT_BOX, XnotesIcons.textBox),
    MARKUP(Tool.MARKUP, XnotesIcons.markup),
    // Insert menu (paperclip, as on Android)
    IMAGE(Tool.IMAGE, XnotesIcons.paperclip),
    // History & utility buttons
    UNDO("undo", XnotesIcons.undo),
    REDO("redo", XnotesIcons.redo),
    SEARCH("search_in_doc", XnotesIcons.search),
    AI("ai_label", XnotesIcons.ai),
    READING_MODE("reading_mode", XnotesIcons.bookOpen),
    DELETE("selection_delete", XnotesIcons.trash),
    CUT("selection_cut", XnotesIcons.cut),
    COPY("selection_copy", XnotesIcons.copy),
    PASTE("selection_paste", XnotesIcons.paste),
    DUPLICATE("selection_duplicate", XnotesIcons.duplicate),
    CROP("crop_image", XnotesIcons.crop),
    HEADING("text_heading", XnotesIcons.heading),
    BOLD("text_bold", XnotesIcons.bold),
    ITALIC("text_italic", XnotesIcons.italic),
    UNDERLINE("underline", XnotesIcons.underline),
    STRIKE("strikethrough", XnotesIcons.strikethrough),
    LIST("text_list", XnotesIcons.listBullet),
    LIST_ORDERED("text_ordered_list", XnotesIcons.listOrdered),
    LIST_CHECK("text_checklist", XnotesIcons.checkboxItem),
    CODE("text_code", XnotesIcons.code),
    TABLE("text_table", XnotesIcons.table),
    SLASH("text_slash_menu", XnotesIcons.slash),
    SETTINGS("settings", XnotesIcons.settings);

    constructor(tool: Tool, icon: ImageVector) : this(tool.id, icon, tool)

    /** Exhaustive per-document tool placement matching shared ToolbarLayout scopes. */
    fun visibleFor(canvas: Boolean, hasPdf: Boolean): Boolean = when (this) {
        PEN, HIGHLIGHTER, ERASER, PAN, SELECT, LASSO, SCREENSHOT, TAPE, SHAPE, RULER, TEXT, IMAGE -> true
        TEXT_BOX, INSERT_SPACE -> !canvas
        MARKUP -> !canvas && hasPdf
        MAP -> canvas
        BACK, PAGES, CONTENTS, LAYERS, UNDO, REDO, SEARCH, AI, READING_MODE,
        DELETE, CUT, COPY, PASTE, DUPLICATE, CROP,
        HEADING, BOLD, ITALIC, UNDERLINE, STRIKE, LIST, LIST_ORDERED, LIST_CHECK, CODE, TABLE, SLASH, SETTINGS -> false
    }
}

@Composable
internal fun EditorToolbar(
    filename: String,
    editor: InkEditor?,
    dark: Boolean,
    titleStyle: TextStyle,
    backToMap: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
    back: () -> Unit,
) {
    // In reading mode on paged notes/PDFs, the full-width bar hides so ReadingIslandsOverlay floats over the page.
    if (editor != null && editor.readingMode && editor.session.note != null) return
    val palette = ToolbarPalette.forTheme(dark)
    Row(Modifier.fillMaxWidth().height(ToolbarSize.bar), verticalAlignment = Alignment.CenterVertically) {
        ToolbarIcon(ToolbarButton.BACK, palette, onClick = back)
        if (backToMap != null) {
            BackToMapPill(editor, palette, titleStyle, backToMap)
        }
        if (filename.isNotEmpty()) {
            val titleWidth = if (editor == null) Modifier.weight(1f) else Modifier.widthIn(max = ToolbarSize.maxFilename)
            BasicText(
                filename, titleWidth.padding(end = Space.s12),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = titleStyle,
            )
        }
        if (editor != null) {
            if (editor.readOnly) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    if (editor.session.note != null) {
                        val pagesShown = editor.panels.shown == Panel.PAGES
                        ToolbarIcon(ToolbarButton.PAGES, palette, chosen = pagesShown) {
                            editor.panels.shown = if (pagesShown) null else Panel.PAGES
                        }
                        if (editor.hasPdf) {
                            val contentsShown = editor.panels.shown == Panel.CONTENTS
                            ToolbarIcon(ToolbarButton.CONTENTS, palette, chosen = contentsShown) {
                                editor.panels.shown = if (contentsShown) null else Panel.CONTENTS
                            }
                        }
                        ToolbarIcon(ToolbarButton.SEARCH, palette, chosen = editor.search.open) {
                            if (editor.search.open) editor.search.close() else editor.search.show()
                        }
                    }
                    BasicText(
                        text("read_only_other_window"),
                        Modifier.padding(horizontal = Space.s12),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = titleStyle.copy(color = palette.secondary),
                    )
                }
            } else {
                val isCanvas = editor.session.canvas != null
                val hasPdf = editor.hasPdf
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    PanelActions(editor, palette)
                    ToolbarSeparator(palette)
                    // Writing group
                    ToolGroup(editor, listOf(ToolbarButton.PEN, ToolbarButton.HIGHLIGHTER, ToolbarButton.ERASER), isCanvas, hasPdf, palette)
                    ToolbarSeparator(palette)
                    // Navigation, selection & capture group
                    ToolGroup(
                        editor,
                        listOf(ToolbarButton.PAN, ToolbarButton.SELECT, ToolbarButton.LASSO, ToolbarButton.INSERT_SPACE, ToolbarButton.SCREENSHOT),
                        isCanvas, hasPdf, palette,
                    )
                    ToolbarSeparator(palette)
                    // Tape, shapes, mind map & text group
                    ToolGroup(
                        editor,
                        listOf(ToolbarButton.TAPE, ToolbarButton.SHAPE, ToolbarButton.MAP, ToolbarButton.TEXT, ToolbarButton.TEXT_BOX, ToolbarButton.MARKUP),
                        isCanvas, hasPdf, palette,
                    )
                    ToolbarSeparator(palette)
                    val focused = LocalWorkspace.current?.let { it.focused.editor === editor } ?: true
                    ToolbarIcon(ToolbarButton.RULER, palette, chosen = focused && editor.ruler.visible,
                        enabled = !editor.active) {
                        editor.popup = null
                        editor.ruler.toggle()
                    }
                    // Insert (paperclip)
                    ToolButton(editor, ToolbarButton.IMAGE, palette)
                    ToolbarSeparator(palette)
                    if (editor.tool == Tool.TEXT) editor.textSurface?.formatButtons(palette) else InkSwatches(editor, palette)
                    ToolbarSeparator(palette)
                    ToolbarIcon(ToolbarButton.UNDO, palette, enabled = !editor.active && editor.canUndo) { editor.replay(true) }
                    ToolbarIcon(ToolbarButton.REDO, palette, enabled = !editor.active && editor.canRedo) { editor.replay(false) }
                }
                if (!isCanvas) {
                    ToolbarIcon(ToolbarButton.SEARCH, palette, chosen = editor.search.open, enabled = !editor.active) {
                        if (editor.search.open) editor.search.close() else editor.search.show()
                    }
                }
                ToolbarIcon(ToolbarButton.AI, palette, chosen = editor.aiOpen, enabled = !editor.active) {
                    editor.aiOpen = !editor.aiOpen
                    if (editor.aiOpen) editor.aiCollapsed = false
                }
                if (!isCanvas) {
                    ToolbarIcon(ToolbarButton.READING_MODE, palette, chosen = false, enabled = !editor.active) {
                        editor.toggleReadingMode()
                    }
                }
                SettingsButton(editor, palette)
            }
        }
        trailing()
    }
}

@Composable
private fun ToolGroup(
    editor: InkEditor,
    buttons: List<ToolbarButton>,
    isCanvas: Boolean,
    hasPdf: Boolean,
    palette: ToolbarPalette,
) {
    for (button in buttons) {
        if (button.tool != null && button.visibleFor(isCanvas, hasPdf)) {
            ToolButton(editor, button, palette)
        }
    }
}

@Composable
private fun ToolbarSeparator(palette: ToolbarPalette) {
    Box(
        Modifier
            .padding(horizontal = Space.s4)
            .width(MenuSize.hairline)
            .height(ToolbarSize.rule)
            .background(palette.border),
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
            BasicText(
                text("map2_back_to_map"),
                maxLines = 1,
                style = titleStyle.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium),
            )
        }
    }
}

@Composable
internal fun ToolbarIcon(
    button: ToolbarButton,
    palette: ToolbarPalette,
    chosen: Boolean? = null,
    enabled: Boolean = true,
    iconOverride: ImageVector? = null,
    onClick: () -> Unit,
) {
    val label = text(button.labelKey)
    val motion = LocalToolbarMotion.current
    if (motion != null) DisposableEffect(motion, button) {
        onDispose { motion.positions.current.remove(button) }
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.85f else 1f,
        spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium),
        label = "toolPress",
    )
    Box(
        Modifier.size(ToolbarSize.button)
            .then(motion?.button(button) ?: Modifier)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                if (chosen != null) selected = chosen
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(ToolbarSize.circle).drawBehind {
                if (chosen == true) drawCircle(palette.selectionBackground)
            },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                iconOverride ?: button.icon, contentDescription = null,
                modifier = Modifier.size(ToolbarSize.icon).graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
                colorFilter = ColorFilter.tint(palette.tint(chosen == true, enabled)),
            )
        }
    }
}
