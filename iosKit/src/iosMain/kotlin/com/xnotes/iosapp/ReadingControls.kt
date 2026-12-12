package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.xnotes.core.model.Bookmark
import com.xnotes.core.model.PageNumbering
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlinx.coroutines.delay

@Composable
internal fun ZoomControl(editor: InkEditor, palette: ToolbarPalette, style: TextStyle, modifier: Modifier) {
    val locked = editor.zoomLocked
    val tick = editor.zoomTick
    var visible by remember(editor) { mutableStateOf(false) }
    LaunchedEffect(tick, locked) {
        if (tick == 0 || locked) return@LaunchedEffect
        visible = true
        delay(1500)
        visible = false
    }
    if (!visible && !locked) return
    val tint = if (locked) palette.selectionForeground else palette.text
    Row(modifier.clip(RoundedCornerShape(MinTouchTarget)).background(if (locked) palette.selectionBackground else palette.menu)
        .border(Dp.Hairline, palette.border, RoundedCornerShape(MinTouchTarget))
        .clickable(role = Role.Button, onClickLabel = text(if (locked) "unlock_zoom" else "lock_zoom")) { editor.zoomLocked = !locked }
        .height(MinTouchTarget).padding(horizontal = Space.s16),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        BasicText(editor.zoomPercent.toString() + "%", style = style.copy(color = tint))
        Image(if (locked) XnotesIcons.lock else XnotesIcons.unlock, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(tint))
    }
}
