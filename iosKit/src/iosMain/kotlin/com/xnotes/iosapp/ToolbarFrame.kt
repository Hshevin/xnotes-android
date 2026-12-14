package com.xnotes.iosapp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.settings.ToolbarLook
import com.xnotes.settings.ToolbarPosition
import com.xnotes.settings.ToolbarSize

/** What the editor's bar draws its tools at, and the edge it runs along. */
internal class Bar(val button: Dp, val circle: Dp, val icon: Dp, val swatch: Dp, val rule: Dp, val position: ToolbarPosition = ToolbarPosition.TOP) {
    val vertical get() = position.vertical
    /** Across the bar: one button with a little air either side. */
    val thickness get() = button + 8.dp
}

/** Every size keeps a [MinTouchTarget] button; the smaller ones shrink only what is drawn inside it. */
internal fun barOf(look: ToolbarLook): Bar = when (look.size) {
    ToolbarSize.COMPACT -> Bar(MinTouchTarget, 32.dp, 20.dp, 24.dp, 22.dp, look.position)
    ToolbarSize.REGULAR -> Bar(52.dp, 38.dp, 22.dp, 28.dp, 26.dp, look.position)
    ToolbarSize.COMFORTABLE -> Bar(56.dp, 42.dp, 26.dp, 34.dp, 30.dp, look.position)
}

internal val LocalBar = staticCompositionLocalOf { barOf(ToolbarLook()) }

/** Puts [bar] along the edge [look] names and [content] in the rest. Moving the bar keeps the drawing surface. */
@Composable
internal fun ToolbarAround(look: ToolbarLook, modifier: Modifier = Modifier, bar: @Composable () -> Unit, content: @Composable () -> Unit) {
    val metrics = remember(look) { barOf(look) }
    Layout(
        contents = listOf({ CompositionLocalProvider(LocalBar provides metrics, content = bar) }, { Box(propagateMinConstraints = true) { content() } }),
        modifier = modifier,
    ) { (bars, contents), constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val vertical = look.position.vertical
        val placed = bars.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val room = placed.maxOfOrNull { if (vertical) it.width else it.height } ?: 0
        val inner = if (vertical) constraints.copy(minWidth = w - room, maxWidth = w - room, minHeight = h)
            else constraints.copy(minHeight = h - room, maxHeight = h - room, minWidth = w)
        val body = contents.map { it.measure(inner) }
        layout(w, h) {
            body.forEach { it.place(if (look.position == ToolbarPosition.LEFT) room else 0, if (look.position == ToolbarPosition.TOP) room else 0) }
            placed.forEach {
                it.place(
                    if (look.position == ToolbarPosition.RIGHT) w - room else if (vertical) 0 else (w - it.width) / 2,
                    if (look.position == ToolbarPosition.BOTTOM) h - room else if (vertical) (h - it.height) / 2 else 0,
                )
            }
        }
    }
}

/** The bar's own surface: a strip ruled off from the page, or a rounded pill standing clear of its edge. */
@Composable
internal fun Modifier.barSurface(look: ToolbarLook, palette: ToolbarPalette): Modifier {
    if (look.floating) {
        val shape = uiShape(MenuSize.corner)
        return padding(Space.s8).clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape).glidePillExtent(look.position.vertical)
    }
    return (if (look.position.vertical) fillMaxHeight() else fillMaxWidth()).background(palette.menu).drawBehind {
        val line = MenuSize.hairline.toPx()
        when (look.position) {
            ToolbarPosition.TOP -> drawRect(palette.border, Offset(0f, size.height - line), Size(size.width, line))
            ToolbarPosition.BOTTOM -> drawRect(palette.border, Offset.Zero, Size(size.width, line))
            ToolbarPosition.LEFT -> drawRect(palette.border, Offset(size.width - line, 0f), Size(line, size.height))
            ToolbarPosition.RIGHT -> drawRect(palette.border, Offset.Zero, Size(line, size.height))
        }
    }
}

/** One line of tools along the bar: [content] centres while it fits and scrolls once it overflows, while [leading] and [trailing] stay pinned at the ends. */
@Composable
internal fun BarLine(
    hug: Boolean,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val bar = LocalBar.current
    val scroll = rememberBarScrollState(bar.vertical)
    if (bar.vertical) Box(Modifier.width(bar.thickness).then(if (hug) Modifier else Modifier.fillMaxHeight())) {
        Column(Modifier.then(if (hug) Modifier else Modifier.fillMaxHeight()), horizontalAlignment = Alignment.CenterHorizontally) {
            if (leading != null) Column(Modifier.padding(top = Space.s4), horizontalAlignment = Alignment.CenterHorizontally) { leading() }
            Column(
                Modifier.weight(1f, fill = !hug).barGlideViewport().clipToBounds().verticalScroll(scroll, overscrollEffect = null).padding(vertical = Space.s4),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) { CompositionLocalProvider(LocalBarScrolled provides true, content = content) }
            if (trailing != null) Column(horizontalAlignment = Alignment.CenterHorizontally) { trailing() }
        }
        BarGlideLeaving()
    } else Box(Modifier.height(bar.thickness).then(if (hug) Modifier else Modifier.fillMaxWidth())) {
        Row(Modifier.then(if (hug) Modifier else Modifier.fillMaxWidth()), verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) Row(Modifier.padding(start = Space.s4), verticalAlignment = Alignment.CenterVertically) { leading() }
            Row(
                Modifier.weight(1f, fill = !hug).barGlideViewport().clipToBounds().horizontalScroll(scroll, overscrollEffect = null).padding(horizontal = Space.s4),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) { CompositionLocalProvider(LocalBarScrolled provides true, content = content) }
            if (trailing != null) Row(verticalAlignment = Alignment.CenterVertically) { trailing() }
        }
        BarGlideLeaving()
    }
}

/** Opens a tool's menu on the page side of the bar, kept within the window. */
internal class BesideBar(private val edge: Int, private val position: ToolbarPosition) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        fun within(at: Int, size: Int, room: Int) = at.coerceAtMost(room - size - edge).coerceAtLeast(edge)
        val x = when (position) {
            ToolbarPosition.LEFT -> anchorBounds.right + edge / 2
            ToolbarPosition.RIGHT -> anchorBounds.left - popupContentSize.width - edge / 2
            else -> within(anchorBounds.left, popupContentSize.width, windowSize.width)
        }
        val y = when (position) {
            ToolbarPosition.TOP -> anchorBounds.bottom
            ToolbarPosition.BOTTOM -> (anchorBounds.top - popupContentSize.height - edge / 2).coerceAtLeast(edge)
            else -> within(anchorBounds.top, popupContentSize.height, windowSize.height)
        }
        return IntOffset(x, y)
    }
}

@Composable
internal fun rememberBesideBar(): PopupPositionProvider {
    val edge = with(LocalDensity.current) { MenuSize.edge.roundToPx() }
    val position = LocalBar.current.position
    return remember(edge, position) { BesideBar(edge, position) }
}
