package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.canvas.Selected
import com.xnotes.core.model.Arrange
import com.xnotes.core.model.AudioItem
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.DrawStyle
import com.xnotes.core.model.ImageItem
import com.xnotes.core.model.Labelled
import com.xnotes.core.model.TapePattern
import com.xnotes.core.model.TextItem
import com.xnotes.core.tools.ToolConversions
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.home.HomeMenu
import com.xnotes.iosapp.home.IosShare
import com.xnotes.iosapp.home.MenuRow
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import com.xnotes.kio.KFiles
import okio.Path
import platform.UIKit.UIPasteboard
import platform.UniformTypeIdentifiers.UTTypePNG
import kotlin.math.roundToInt

internal class SelectionClipboard {
    var items by mutableStateOf(emptyList<CanvasItem>())
}

/** The floating bar's buttons, in Android's order: a selection's own, or what a tapped spot offers. */
internal fun selectionMenuButtons(
    members: Boolean,
    canPaste: Boolean,
    singleImage: Boolean = false,
    lockedHere: Boolean = false,
    textBox: Boolean = false,
    singleAudio: Boolean = false,
    audioPlaying: Boolean = false,
): List<ToolbarButton> = buildList {
    if (members) {
        if (singleAudio) add(if (audioPlaying) ToolbarButton.PAUSE_AUDIO else ToolbarButton.PLAY_AUDIO)
        if (singleImage) add(ToolbarButton.CROP)
        if (textBox) addAll(listOf(ToolbarButton.EDIT_TEXT, ToolbarButton.BOX_STYLE))
        addAll(listOf(ToolbarButton.DELETE, ToolbarButton.CUT, ToolbarButton.COPY, ToolbarButton.ARRANGE, ToolbarButton.DUPLICATE, ToolbarButton.MORE))
    } else {
        if (lockedHere) add(ToolbarButton.UNLOCK)
        if (canPaste) add(ToolbarButton.PASTE)
    }
}

private enum class SelectionSheet { ARRANGE, MORE, STYLE, BOX }

/** Floats above the settled selection (below it when there is no room), clear of the rotate grip; hidden while dragging. */
@Composable
internal fun SelectionMenu(editor: InkEditor, palette: ToolbarPalette) {
    val selection = editor.selection ?: return
    if (!editor.selecting || editor.active) return
    val anchor = selection.anchor ?: return
    editor.revision // Unlocking changes what the spot offers without moving it.
    val singleImage = selection.members.singleOrNull()?.item as? ImageItem
    val singleAudio = selection.members.singleOrNull()?.item as? AudioItem
    val audioPlaying = singleAudio != null && com.xnotes.iosapp.audio.Playback.session?.let { it.item === singleAudio && it.playing } == true
    val locked = if (selection.members.isEmpty()) selection.spot?.let(selection.edits::lockedAt) else null
    val buttons = selectionMenuButtons(selection.members.isNotEmpty(), selection.canPaste, singleImage != null, locked != null, selection.edits.textBox != null, singleAudio != null, audioPlaying)
    if (buttons.isEmpty()) return
    var sheet by remember(selection.members) { mutableStateOf<SelectionSheet?>(null) }
    var renamingAudio by remember(selection.members) { mutableStateOf<AudioItem?>(null) }
    val shape = RoundedCornerShape(MenuSize.corner)
    Layout({
        Row(Modifier.clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)) {
            for (button in buttons) Box {
                MenuIcon(button, palette) {
                    when (button) {
                        ToolbarButton.DELETE -> selection.delete()
                        ToolbarButton.CUT -> selection.cut()
                        ToolbarButton.COPY -> selection.copy()
                        ToolbarButton.ARRANGE -> sheet = SelectionSheet.ARRANGE
                        ToolbarButton.DUPLICATE -> selection.insert(true)
                        ToolbarButton.MORE -> sheet = SelectionSheet.MORE
                        ToolbarButton.PASTE -> selection.insert(false)
                        ToolbarButton.UNLOCK -> locked?.let(selection.edits::unlock)
                        ToolbarButton.EDIT_TEXT -> editor.typeInto(selection.single)
                        ToolbarButton.BOX_STYLE -> sheet = SelectionSheet.BOX
                        ToolbarButton.CROP -> if (singleImage != null) editor.croppingImage = singleImage
                        ToolbarButton.PLAY_AUDIO, ToolbarButton.PAUSE_AUDIO -> singleAudio?.let(editor.audio::playOrToggle)
                        else -> error("not a selection action: $button")
                    }
                }
                if (button == ToolbarButton.ARRANGE && sheet == SelectionSheet.ARRANGE) HomeMenu({ sheet = null }) {
                    for ((how, label) in ARRANGE_ROWS) MenuRow(text(label)) { sheet = null; selection.edits.arrange(how) }
                }
                if (button == ToolbarButton.BOX_STYLE && sheet == SelectionSheet.BOX) selection.edits.textBox?.let { box ->
                    StyleSheet(text("box_style"), palette, { sheet = null }) { BoxStyleControls(editor, box.box, selection.edits::restyleBox) }
                }
                if (button == ToolbarButton.MORE) when (sheet) {
                    SelectionSheet.MORE -> MoreMenu(editor, selection.edits, singleAudio, { sheet = null }, { renamingAudio = it }) { sheet = SelectionSheet.STYLE }
                    SelectionSheet.STYLE -> StylePopup(editor, selection.edits, palette) { sheet = null }
                    else -> Unit
                }
            }
        }
    }, Modifier.fillMaxSize()) { measurables, constraints ->
        val bar = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val gap = MenuSize.gap.roundToPx(); val edge = MenuSize.edge.roundToPx()
        fun px(points: Double) = points.toFloat().dp.toPx().roundToInt()
        val x = (px(anchor.x + anchor.w / 2) - bar.width / 2).coerceIn(edge, maxOf(edge, constraints.maxWidth - bar.width - edge))
        val above = px(anchor.y) - gap - bar.height
        val y = if (above >= edge) above else minOf(px(anchor.y + anchor.h) + gap, constraints.maxHeight - bar.height - edge)
        layout(constraints.maxWidth, constraints.maxHeight) { bar.place(x, y) }
    }
    renamingAudio?.let { audioItem ->
        RenameAudioDialog(audioItem, palette, onConfirm = { next ->
            renamingAudio = null
            editor.audio.rename(audioItem, next)
        }) { renamingAudio = null }
    }
}

/** Top of the stack first. */
private val ARRANGE_ROWS = listOf(
    Arrange.FRONT to "bring_to_front", Arrange.FORWARD to "bring_forward",
    Arrange.BACKWARD to "send_backward", Arrange.BACK to "send_to_back",
)

@Composable
private fun MoreMenu(
    editor: InkEditor,
    edits: SelectionEdits,
    singleAudio: AudioItem?,
    dismiss: () -> Unit,
    onRenameAudio: (AudioItem) -> Unit,
    style: () -> Unit,
) {
    val controller = LocalUIViewController.current
    val look = edits.look
    HomeMenu(dismiss) {
        if (singleAudio != null) {
            MenuRow(text("rename"), XnotesIcons.edit) { dismiss(); onRenameAudio(singleAudio) }
            MenuRow(text("audio_save"), XnotesIcons.download) {
                dismiss()
                val file = editor.audio.exportFile(singleAudio)
                if (file != null) IosShare.saveFiles(controller, listOf(file))
                else editor.showNotice(text("err_audio_unplayable"))
            }
            MenuRow(text("audio_share"), XnotesIcons.share) {
                dismiss()
                val file = editor.audio.exportFile(singleAudio)
                if (file != null) IosShare.shareFiles(controller, listOf(file))
                else editor.showNotice(text("err_audio_unplayable"))
            }
            MenuRow(text("audio_unlink"), XnotesIcons.unlink) { dismiss(); editor.audio.unlinkInk(singleAudio) }
        }
        if (look.canRestyle || look.canFill) MenuRow(text("change_style"), XnotesIcons.palette, onClick = style)
        if (edits.canLabel) MenuRow(text("shape_label"), XnotesIcons.text) { dismiss(); editor.typeInto(editor.selection?.single) }
        if (edits.canReroute) MenuRow(text("connector_reroute"), XnotesIcons.magicWand) { dismiss(); edits.reroute() }
        if (look.canMirror) {
            MenuRow(text("mirror_left_right"), XnotesIcons.flipHorizontal) { dismiss(); edits.mirror(upsideDown = false) }
            MenuRow(text("mirror_upside_down"), XnotesIcons.flipVertical) { dismiss(); edits.mirror(upsideDown = true) }
        }
        if (edits.canGroup) MenuRow(text("group"), XnotesIcons.group) { dismiss(); edits.group() }
        if (edits.canUngroup) MenuRow(text("ungroup"), XnotesIcons.ungroup) { dismiss(); edits.ungroup() }
        MenuRow(text("lock"), XnotesIcons.lock) { dismiss(); edits.lock() }
        MenuRow(text("copy_as_image"), XnotesIcons.image) {
            dismiss()
            val png = edits.copyAsImage()
            if (png != null) UIPasteboard.generalPasteboard.setData(png.toNSData(), UTTypePNG.identifier)
            editor.notice = text(if (png != null) "image_copied" else "err_copy_image")
        }
        MenuRow(text("share_as_image"), XnotesIcons.share) {
            dismiss()
            val file = edits.copyAsImage()?.let { png -> runCatching { selectionImageFile(editor, png) }.getOrNull() }
            if (file != null) IosShare.shareFiles(controller, listOf(file)) else editor.notice = text("err_share_image")
        }
    }
}

private fun selectionImageFile(editor: InkEditor, png: ByteArray): Path {
    val dir = KFiles.tempDirectory() / "selection-images"
    KFiles.system.deleteRecursively(dir)
    KFiles.system.createDirectories(dir)
    val name = DocumentKind.stripSuffix(editor.fileName).replace('/', '_').ifBlank { text("untitled") }
    return (dir / "$name.png").also { file -> KFiles.system.write(file) { write(png) } }
}

/** "Change style": the toolbar's swatches for the line and the fill, and the thickness. Each choice is one undo step. */
@Composable
private fun StylePopup(editor: InkEditor, edits: SelectionEdits, palette: ToolbarPalette, dismiss: () -> Unit) {
    val look = edits.look
    StyleSheet(text("change_style"), palette, dismiss) {
        if (look.canRestyle) {
            PanelCaption(text("caption_colour"))
            ColorFlow { SwatchDots(editor, look.color, palette) { edits.restyle(it, null) } }
        }
        edits.tapePattern?.let { pattern ->
            PanelCaption(text("caption_pattern"))
            PanelSegmented(TapePattern.entries.map { text("tape_" + it.id) }, pattern.ordinal) { edits.setTapePattern(TapePattern.entries[it]) }
        }
        if (look.canFill) {
            PanelCaption(text("caption_fill_colour"))
            FillChoices(editor, look.color, look.fill?.withAlpha(255)?.takeIf { it != look.color?.withAlpha(255) }, palette) { edits.refill(it) }
        }
        edits.count?.let { CountRow(it.kind, it.n, it.range, palette, edits::setCount) }
        if (look.canRestyle) {
            val step = ToolConversions.WIDTH_STEP
            PanelSlider(text("caption_thickness"), ((look.width ?: DrawStyle.MIN_WIDTH) / step).roundToInt(),
                (DrawStyle.MIN_WIDTH / step).roundToInt()..(DrawStyle.MAX_WIDTH / step).roundToInt(),
                { (it * step).let { w -> if (w % 1.0 == 0.0) "${w.toInt()}" else "$w" } }, held = true) { edits.restyle(null, it * step) }
        }
    }
}

/** A small sheet of style controls under the bar's button. */
@Composable
private fun StyleSheet(title: String, palette: ToolbarPalette, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val edge = with(LocalDensity.current) { MenuSize.edge.roundToPx() }
    val shape = RoundedCornerShape(MenuSize.corner)
    Popup(remember(edge) { BelowAnchor(edge) }, onDismissRequest = dismiss, properties = PopupProperties(focusable = true)) {
        CompositionLocalProvider(LocalPanelPalette provides palette) {
            Column(Modifier.width(340.dp).clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape).padding(Space.s16),
                verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                PanelText(title, Modifier.semantics { heading() }, weight = FontWeight.Medium)
                content()
            }
        }
    }
}

/** Opens the keyboard on a text box's words, or on a shape or line's label. */
private fun InkEditor.typeInto(row: Selected?) {
    val (page, item) = row ?: return
    val surface = textSurface ?: return
    val sheet = page.takeIf { session.note != null }
    when (item) {
        is TextItem -> surface.editBox(item, sheet)
        is Labelled -> surface.editLabel(item, sheet)
        else -> Unit
    }
}

@Composable
private fun MenuIcon(button: ToolbarButton, palette: ToolbarPalette, onClick: () -> Unit) {
    val label = text(button.labelKey)
    Box(
        Modifier.size(MenuSize.button).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Image(button.icon, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(palette.text)) }
}
