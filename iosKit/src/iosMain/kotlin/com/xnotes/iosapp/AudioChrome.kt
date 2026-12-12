package com.xnotes.iosapp

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.audio.AudioPill
import com.xnotes.core.audio.AudioTime
import com.xnotes.core.model.AudioItem
import com.xnotes.iosapp.audio.Playback
import com.xnotes.iosapp.audio.Recording
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import kotlinx.coroutines.delay
import kotlin.math.sqrt

/** A play triangle, or two pause bars while [playing], filled in [color]. */
@Composable
internal fun PlayGlyph(playing: Boolean, color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        if (playing) {
            drawRect(color, Offset(w * 0.18f, h * 0.12f), Size(w * 0.22f, h * 0.76f))
            drawRect(color, Offset(w * 0.6f, h * 0.12f), Size(w * 0.22f, h * 0.76f))
        } else {
            val p = Path().apply {
                moveTo(w * 0.2f, h * 0.08f)
                lineTo(w * 0.92f, h * 0.5f)
                lineTo(w * 0.2f, h * 0.92f)
                close()
            }
            drawPath(p, color)
        }
    }
}

/** The recording dot's red, the colour every recorder uses for it, whatever the theme. */
private val REC_RED = Color(0xFFFF5449)

/** Air along the bar, so a chip sits as far from its neighbours as two buttons sit apart. */
private fun Modifier.chipAir(vertical: Boolean) = padding(
    horizontal = if (vertical) 0.dp else Space.s4,
    vertical = if (vertical) Space.s4 else 0.dp,
)

/** Beside Insert while this pane records: inverted chip with beating red dot and timer; tap opens controls. */
@Composable
internal fun RecordingChip(session: Recording.Session, palette: ToolbarPalette) {
    val bar = LocalBar.current
    var open by remember { mutableStateOf(false) }
    val time = AudioTime.format(session.seconds * 1000)
    val label = text("recording_chip").replace("%1\$s", time)
    val fg = if (session.paused) palette.text else palette.selectionForeground
    val shape = RoundedCornerShape(bar.circle / 2)
    val pulse = rememberInfiniteTransition(label = "rec")
    val dotAlpha by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 0.3f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
        label = "dot",
    )
    Box(Modifier.chipAir(bar.vertical)) {
        val base = Modifier
            .clip(shape)
            .then(
                if (session.paused) Modifier.border(MenuSize.hairline, palette.text, shape)
                else Modifier.background(palette.selectionBackground),
            )
            .clickable(role = Role.Button) { open = !open }
            .semantics { contentDescription = label }
        val marker: @Composable () -> Unit = {
            if (session.paused) PlayGlyph(true, fg, 11.dp)
            else Box(Modifier.size(10.dp).clip(CircleShape).background(REC_RED.copy(alpha = dotAlpha)))
        }
        val timeStyle = TextStyle(color = fg, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium)
        if (bar.vertical) {
            Column(
                base.width(bar.circle).padding(vertical = Space.s8),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.s2),
            ) {
                marker()
                for (part in time.split(':')) BasicText(part, style = timeStyle.copy(fontSize = TextSize.caption))
            }
        } else {
            Row(
                base.height(bar.circle).padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s8),
            ) {
                marker()
                BasicText(time, maxLines = 1, style = timeStyle)
            }
        }
        if (open) {
            Popup(
                popupPositionProvider = rememberBesideBar(),
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                val menuShape = RoundedCornerShape(MenuSize.corner)
                val rowStyle = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
                Column(
                    Modifier.width(240.dp).clip(menuShape).background(palette.menu)
                        .border(MenuSize.hairline, palette.border, menuShape)
                        .padding(vertical = Space.s6),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = Space.s16, vertical = Space.s6),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text(if (session.paused) "recording_paused" else "recording"),
                            Modifier.weight(1f),
                            style = TextStyle(color = palette.secondary, fontSize = TextSize.label),
                        )
                        LevelMeter(session, palette.text, palette.border)
                    }
                    if (session.paused) {
                        AudioMenuRow(XnotesIcons.mic, text("recording_resume"), palette, rowStyle) { open = false; Recording.resume() }
                    } else {
                        AudioMenuRow(XnotesIcons.pause, text("recording_pause"), palette, rowStyle) { open = false; Recording.pause() }
                    }
                    AudioMenuRow(XnotesIcons.stop, text("recording_stop_place"), palette, rowStyle) { open = false; Recording.stop() }
                    Box(Modifier.fillMaxWidth().padding(vertical = Space.s4).height(MenuSize.hairline).background(palette.border))
                    AudioMenuRow(XnotesIcons.trash, text("recording_discard"), palette, rowStyle) { open = false; Recording.discard() }
                }
            }
        }
    }
}

@Composable
private fun LevelMeter(session: Recording.Session, on: Color, off: Color) {
    val history = remember { mutableStateListOf<Float>().apply { repeat(12) { add(0f) } } }
    LaunchedEffect(session) {
        while (true) {
            history.removeAt(0)
            history.add(if (session.paused) 0f else session.level)
            delay(90)
        }
    }
    Canvas(Modifier.width(58.dp).height(16.dp)) {
        val barW = 3.dp.toPx()
        val step = size.width / history.size
        for ((i, l) in history.withIndex()) {
            val h = maxOf(barW, sqrt(l) * size.height)
            drawRoundRect(
                color = if (session.paused) off else on,
                topLeft = Offset(i * step, (size.height - h) / 2f),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2f),
            )
        }
    }
}

/** Beside Insert while a recording's player is open in this pane. */
@Composable
internal fun PlaybackChip(session: Playback.Session, palette: ToolbarPalette) {
    val bar = LocalBar.current
    var open by remember { mutableStateOf(false) }
    val time = AudioTime.format(session.position, session.duration >= 3_600_000)
    val fg = palette.selectionForeground
    val label = text("audio_chip").replace("%1\$s", time)
    val shape = RoundedCornerShape(bar.circle / 2)
    val timeStyle = TextStyle(color = fg, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium)
    Box(Modifier.chipAir(bar.vertical)) {
        val base = Modifier
            .clip(shape)
            .background(palette.selectionBackground)
            .clickable(role = Role.Button) { open = !open }
            .semantics { contentDescription = label }
        if (bar.vertical) {
            Column(
                base.width(bar.circle).padding(vertical = Space.s8),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.s2),
            ) {
                PlayGlyph(session.playing, fg, 11.dp)
                for (part in time.split(':')) BasicText(part, style = timeStyle.copy(fontSize = TextSize.caption))
            }
        } else {
            Row(
                base.height(bar.circle).padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                PlayGlyph(session.playing, fg, 12.dp)
                BasicText(time, maxLines = 1, style = timeStyle)
            }
        }
        if (open) PlayerPanel(session, palette) { open = false }
    }
}

/** Floating player panel under the PlaybackChip: waveform scrubber, time, transport, follow, speed, close. */
@Composable
private fun PlayerPanel(session: Playback.Session, palette: ToolbarPalette, onDismiss: () -> Unit) {
    val long = session.duration >= 3_600_000
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val dimStyle = TextStyle(color = palette.secondary, fontSize = TextSize.label)
    val shape = RoundedCornerShape(MenuSize.corner)
    Popup(
        popupPositionProvider = rememberBesideBar(),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = false),
    ) {
        Column(
            Modifier.width(340.dp).clip(shape).background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(horizontal = Space.s16, vertical = Space.s12),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
                Image(XnotesIcons.mic, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.text))
                BasicText(
                    session.item.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = style.copy(fontWeight = FontWeight.Medium),
                )
            }
            AudioScrubber(session, palette.text, palette.border, Modifier.padding(top = Space.s12))
            Row(Modifier.fillMaxWidth().padding(top = Space.s4), horizontalArrangement = Arrangement.SpaceBetween) {
                BasicText(AudioTime.format(session.position, long), style = dimStyle)
                BasicText(AudioTime.format(session.duration, long), style = dimStyle)
            }
            Row(
                Modifier.fillMaxWidth().padding(top = Space.s8),
                horizontalArrangement = Arrangement.spacedBy(Space.s24, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SkipButton(XnotesIcons.skipBack, text("audio_back"), palette) { Playback.skip(-10_000) }
                val playLabel = text(if (session.playing) "audio_pause" else "audio_play")
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(palette.selectionBackground)
                        .clickable(role = Role.Button) { Playback.toggle() }
                        .semantics { contentDescription = playLabel },
                    contentAlignment = Alignment.Center,
                ) {
                    PlayGlyph(session.playing, palette.selectionForeground, 20.dp)
                }
                SkipButton(XnotesIcons.skipForward, text("audio_forward"), palette) { Playback.skip(10_000) }
            }
            Box(Modifier.fillMaxWidth().padding(top = Space.s12, bottom = Space.s4).height(MenuSize.hairline).background(palette.border))
            Row(Modifier.fillMaxWidth().heightIn(min = MinTouchTarget), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.clip(RoundedCornerShape(Space.s8))
                        .clickable(role = Role.Switch) { Playback.follow = !Playback.follow }
                        .padding(vertical = Space.s6, horizontal = Space.s4),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s8),
                ) {
                    Box(
                        Modifier.size(width = 36.dp, height = 22.dp).clip(CircleShape)
                            .background(if (Playback.follow) palette.selectionBackground else palette.fill)
                            .border(MenuSize.hairline, if (Playback.follow) palette.selectionBackground else palette.border, CircleShape)
                            .padding(3.dp),
                        contentAlignment = if (Playback.follow) Alignment.CenterEnd else Alignment.CenterStart,
                    ) {
                        Box(
                            Modifier.size(16.dp).clip(CircleShape)
                                .background(if (Playback.follow) palette.selectionForeground else palette.secondary),
                        )
                    }
                    BasicText(text("audio_follow"), style = style)
                }
                Spacer(Modifier.weight(1f))
                val speedLabel = text("audio_speed")
                val speedShape = RoundedCornerShape(Space.s8)
                Box(
                    Modifier.heightIn(min = 34.dp).widthIn(min = 56.dp).clip(speedShape)
                        .border(MenuSize.hairline, palette.border, speedShape)
                        .clickable(role = Role.Button) { Playback.cycleSpeed() }
                        .semantics { contentDescription = speedLabel }
                        .padding(horizontal = Space.s12, vertical = Space.s6),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(speedText(Playback.speed), style = style.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium))
                }
                Box(
                    Modifier.padding(start = Space.s8).heightIn(min = 36.dp).clip(CircleShape)
                        .clickable(role = Role.Button) { onDismiss(); Playback.close() }
                        .padding(horizontal = Space.s12),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(text("audio_close"), style = style.copy(fontWeight = FontWeight.Medium))
                }
            }
        }
    }
}

private fun speedText(s: Float): String = (if (s == s.toInt().toFloat()) s.toInt().toString() else s.toString()) + "×"

@Composable
private fun SkipButton(icon: ImageVector, label: String, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(
        Modifier.size(MinTouchTarget).clip(CircleShape).clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(icon, null, Modifier.size(26.dp), colorFilter = ColorFilter.tint(palette.secondary))
        BasicText("10", style = TextStyle(color = palette.secondary, fontSize = TextSize.caption, fontWeight = FontWeight.Medium))
    }
}

@Composable
private fun AudioScrubber(session: Playback.Session, played: Color, rest: Color, modifier: Modifier = Modifier) {
    val peaks = session.item.audio.peaks
    val duration = session.duration.coerceAtLeast(1)
    val label = text("audio_seek")
    Canvas(
        modifier
            .fillMaxWidth()
            .height(40.dp)
            .semantics { contentDescription = label }
            .pointerInput(session) {
                detectTapGestures { o -> Playback.seek((o.x / size.width * duration).toInt()) }
            }
            .pointerInput(session) {
                detectHorizontalDragGestures(
                    onDragEnd = { Playback.seek(session.position) },
                ) { change, _ -> Playback.seek((change.position.x / size.width * duration).toInt(), exact = false) }
            },
    ) {
        val barW = 3.dp.toPx()
        val gap = 2.dp.toPx()
        val n = ((size.width + gap) / (barW + gap)).toInt().coerceAtLeast(1)
        val step = (size.width + gap) / n
        val playedN = (n.toLong() * session.position / duration).toInt()
        for (i in 0 until n) {
            val level = if (peaks.isEmpty()) 0f else AudioPill.peakAt(peaks, i, n) / 255f
            val h = maxOf(barW, level * size.height)
            drawRoundRect(
                color = if (i < playedN) played else rest,
                topLeft = Offset(i * step, (size.height - h) / 2f),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2f),
            )
        }
    }
}

@Composable
internal fun AudioMenuRow(
    icon: ImageVector,
    label: String,
    palette: ToolbarPalette,
    style: TextStyle,
    enabled: Boolean = true,
    supporting: String? = null,
    onClick: () -> Unit,
) {
    val tint = if (enabled) palette.text else palette.disabled
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s16, vertical = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s12),
    ) {
        Image(icon, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(tint))
        Column(Modifier.weight(1f)) {
            BasicText(label, style = style.copy(color = tint))
            if (supporting != null) BasicText(supporting, style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
        }
    }
}

/** Monochrome dialog for renaming a selected [AudioItem]. */
@Composable
internal fun RenameAudioDialog(
    item: AudioItem,
    palette: ToolbarPalette,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember(item) { mutableStateOf(item.name) }
    val shape = RoundedCornerShape(MenuSize.corner)
    val fieldShape = RoundedCornerShape(Space.s8)
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(min = 280.dp, max = 360.dp).clip(shape).background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape).padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(text("rename_recording"), Modifier.semantics { heading() }, style = style.copy(fontSize = TextSize.title, fontWeight = FontWeight.SemiBold))
            Box(
                Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).clip(fieldShape)
                    .background(palette.fill).border(MenuSize.hairline, palette.border, fieldShape)
                    .padding(horizontal = Space.s12),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) BasicText(text("audio_name"), style = style.copy(color = palette.secondary))
                BasicTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    textStyle = style,
                    cursorBrush = SolidColor(palette.text),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = text("audio_name") },
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End)) {
                DialogPill(text("cancel"), false, palette, style, onClick = onDismiss)
                DialogPill(text("save"), true, palette, style, enabled = value.isNotBlank()) { onConfirm(value.trim()) }
            }
        }
    }
}

/** Recovery dialog listing unfinished recordings left behind for this document. */
@Composable
internal fun RecordingRecoveryDialog(
    editor: InkEditor,
    palette: ToolbarPalette,
    onDismiss: () -> Unit,
) {
    var revision by remember { mutableIntStateOf(0) }
    val leftovers = remember(editor, revision) { Recording.leftovers(editor.audio.documentId) }
    val shape = RoundedCornerShape(MenuSize.corner)
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(min = 300.dp, max = 420.dp).clip(shape).background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape).padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(text("recording_recovery_title"), Modifier.semantics { heading() }, style = style.copy(fontSize = TextSize.title, fontWeight = FontWeight.SemiBold))
            BasicText(text("recording_recovery_explanation"), style = TextStyle(color = palette.secondary, fontSize = TextSize.body))
            if (leftovers.isEmpty()) {
                BasicText(text("recording_recovery_empty"), style = style.copy(color = palette.secondary))
            } else {
                for (item in leftovers) {
                    val cardShape = RoundedCornerShape(Space.s8)
                    Column(
                        Modifier.fillMaxWidth().clip(cardShape).background(palette.fill)
                            .border(MenuSize.hairline, palette.border, cardShape).padding(Space.s12),
                        verticalArrangement = Arrangement.spacedBy(Space.s8),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            BasicText(item.name.ifBlank { text("recording") }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = style.copy(fontWeight = FontWeight.Medium))
                            BasicText(AudioTime.format(item.durationMs), style = TextStyle(color = palette.secondary, fontSize = TextSize.label))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End)) {
                            DialogPill(text("recording_discard"), false, palette, style) {
                                Recording.discard(item)
                                revision++
                            }
                            DialogPill(text("recording_recovery_restore"), true, palette, style) {
                                val ok = Recording.recover(editor.audio, item)
                                revision++
                                if (ok) onDismiss()
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogPill(text("audio_close"), false, palette, style, onClick = onDismiss)
            }
        }
    }
}

@Composable
private fun DialogPill(
    label: String,
    primary: Boolean,
    palette: ToolbarPalette,
    style: TextStyle,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier.heightIn(min = MinTouchTarget).clip(shape)
            .background(if (primary && enabled) palette.selectionBackground else palette.fill)
            .border(MenuSize.hairline, if (primary && enabled) palette.selectionBackground else palette.border, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s12),
        contentAlignment = Alignment.Center,
    ) {
        val color = when {
            !enabled -> palette.disabled
            primary -> palette.selectionForeground
            else -> palette.text
        }
        BasicText(label, style = style.copy(color = color, fontWeight = FontWeight.Medium))
    }
}
