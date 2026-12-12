package com.xnotes.iosapp.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path

private class MergeRun(val notes: List<Path>, val name: String) {
    @Volatile
    var cancelled = false
}

/** Merge's review: the notes picked, each dragged by its handle into the order they go in, and the new note's name; then the merge itself. */
@Composable
internal fun MergeDialog(picked: List<Path>, done: (NoteMerge.Result) -> Unit, dismiss: () -> Unit) {
    val p = LocalHome.current
    val order = remember { mutableStateListOf(*picked.toTypedArray()) }
    var name by remember { mutableStateOf(DocumentKind.stripSuffix(picked.first().name)) }
    var run by remember { mutableStateOf<MergeRun?>(null) }
    run?.let { r ->
        LaunchedEffect(r) { done(withContext(Dispatchers.Default) { NoteMerge.merge(r.notes, r.name) { r.cancelled } }) }
    }
    val shape = RoundedCornerShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = { if (run == null) dismiss() }) {
        Column(Modifier.width(HomeSize.dialogWidth).heightIn(max = 600.dp).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(Space.s24)) {
            Label(text(if (run == null) "merge_notes" else "merging_notes"), p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium)
            Spacer(Modifier.height(Space.s16))
            if (run == null) {
                val field = RoundedCornerShape(HomeSize.chipCorner)
                Box(Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).clip(field).background(p.surface).border(HomeSize.hairline, p.border, field)
                    .padding(horizontal = Space.s12), contentAlignment = Alignment.CenterStart) {
                    BasicTextField(name, { name = it }, Modifier.fillMaxWidth().semantics { contentDescription = text("new_note_name") }, singleLine = true,
                        textStyle = TextStyle(color = p.text, fontSize = TextSize.title), cursorBrush = SolidColor(p.text), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done))
                }
                Spacer(Modifier.height(Space.s16))
                Label(text("merge_order"), p.textDim, TextSize.label, lines = 2)
                Spacer(Modifier.height(Space.s8))
                MergeOrder(order, Modifier.weight(1f, fill = false))
            }
            Spacer(Modifier.height(Space.s24))
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                DialogButton(text("cancel"), primary = false, enabled = run?.cancelled != true) {
                    run?.let { it.cancelled = true } ?: dismiss()
                }
                if (run == null) DialogButton(text("merge"), primary = true, enabled = name.isNotBlank()) { run = MergeRun(order.toList(), name.trim()) }
            }
        }
    }
}

@Composable
private fun MergeOrder(order: MutableList<Path>, modifier: Modifier) {
    val p = LocalHome.current
    var dragging by remember { mutableStateOf<Path?>(null) }
    var drift by remember { mutableFloatStateOf(0f) }
    val rowPx = with(LocalDensity.current) { MinTouchTarget.toPx() }
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    fun move(path: Path, by: Int): Boolean {
        val from = order.indexOf(path)
        val to = (from + by).coerceIn(0, order.lastIndex)
        if (from < 0 || from == to) return false
        order.add(to, order.removeAt(from))
        return true
    }
    Column(modifier.fillMaxWidth().clip(shape).border(HomeSize.hairline, p.border, shape).verticalScroll(rememberScrollState())) {
        order.forEachIndexed { i, path ->
            key(path) {
                val lifted = dragging == path
                Row(
                    Modifier.fillMaxWidth().height(MinTouchTarget).zIndex(if (lifted) 1f else 0f)
                        .offset { IntOffset(0, if (lifted) drift.roundToInt() else 0) }
                        .background(if (lifted) p.selectionBackground else p.sheet).padding(start = Space.s16),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val fg = if (lifted) p.selectionForeground else p.text
                    Label("${i + 1}", if (lifted) fg else p.textDim, TextSize.body, Modifier.width(22.dp))
                    Label(DocumentKind.stripSuffix(path.name), fg, TextSize.bodyLarge, Modifier.weight(1f))
                    Box(
                        Modifier.size(MinTouchTarget).semantics {
                            contentDescription = text("drag_to_reorder")
                            customActions = listOf(CustomAccessibilityAction(text("move_up")) { move(path, -1) }, CustomAccessibilityAction(text("move_down")) { move(path, 1) })
                        }.pointerInput(path) {
                            detectDragGestures(
                                onDragStart = { dragging = path; drift = 0f },
                                onDragEnd = { dragging = null; drift = 0f },
                                onDragCancel = { dragging = null; drift = 0f },
                            ) { change, amount ->
                                change.consume()
                                drift += amount.y
                                val steps = (drift / rowPx).roundToInt()
                                val from = order.indexOf(path)
                                if (move(path, steps)) drift -= (order.indexOf(path) - from) * rowPx
                            }
                        },
                        contentAlignment = Alignment.Center,
                    ) { Icon(XnotesIcons.grip, if (lifted) fg else p.textDim, 18.dp) }
                }
            }
        }
    }
}
