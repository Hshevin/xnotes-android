package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.zIndex
import com.xnotes.core.tools.ToolbarItem

/**
 * Remembers one bar across its being rebuilt: switching between a note and a canvas swaps the whole
 * toolbar, and a button both bars have glides from its old place to its new one, one only the new
 * bar has fades in, and one only the old bar had fades out where it stood.
 */
internal class BarGlide {
    private var bar: BarTurn? = null

    /** The bar that takes over from the last one; a bar turned the other way starts afresh. */
    fun next(vertical: Boolean): BarTurn {
        val old = bar?.takeIf { it.vertical == vertical }
        return BarTurn(vertical, old?.standing().orEmpty()).also { bar = it }
    }

    /** Clears remembered positions (e.g. after returning to Home) so the next document opens cleanly. */
    fun clear() {
        bar = null
    }
}

/** One piece as the bar before left it: where it was seen, and a session-free snapshot to draw while fading. */
internal class BarPiece(val at: Offset, val ghost: @Composable () -> Unit)

/** One bar's time on screen, from taking over from the pieces [before] it until the next takes over. */
internal class BarTurn(val vertical: Boolean, before: Map<String, BarPiece>) {
    /** What the last bar left; let go once the change is over. */
    var before: Map<String, BarPiece> = before
        private set

    /** 0 while the last bar still stands, 1 once this one does. One clock, so every button keeps step. */
    val progress = Animatable(if (before.isEmpty()) 1f else 0f)

    internal var hostCoords: LayoutCoordinates? = null

    private val places = HashMap<String, Offset>()
    private val ghosts = HashMap<String, @Composable () -> Unit>()
    private val gone = HashSet<String>()

    fun has(key: String) = key in ghosts

    fun enter(key: String, ghost: @Composable () -> Unit) {
        ghosts[key] = ghost
        gone -= key
    }

    fun leave(key: String) {
        gone += key
    }

    fun place(key: String, at: Offset) {
        places[key] = at
    }

    /** How far from [at] the piece is drawn at [t]. */
    fun shift(key: String, at: Offset, t: Float): Offset =
        before[key]?.let { (it.at - at) * (1f - GLIDE_EASING.transform(t)) } ?: Offset.Zero

    /** Pieces where they are seen now, mid-glide included. One taken off a bar that stayed is not among them. */
    fun standing(): Map<String, BarPiece> {
        val whole = gone.containsAll(ghosts.keys)
        return ghosts.filterKeys { it in places && (whole || it !in gone) }.mapValues { (key, ghost) ->
            val at = places.getValue(key)
            BarPiece(at + shift(key, at, progress.value), ghost)
        }
    }

    suspend fun run() {
        if (progress.value == 1f) return
        steadyFrames()
        progress.animateTo(1f, tween(GLIDE_MS, easing = LinearEasing))
        before = emptyMap()
    }
}

/** The glide memory of the bar being drawn; none, and buttons just stand where they are placed. */
internal val LocalBarGlide = staticCompositionLocalOf<BarGlide?> { null }

private val LocalBarTurn = staticCompositionLocalOf<BarTurn?> { null }

private const val GLIDE_MS = 280
private val GLIDE_EASING = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
private const val FADED_SCALE = 0.8f

/** Old buttons are gone by here and new ones come from here on, so the two hardly show through each other. */
private const val OUT_BY = 0.6f
private const val IN_FROM = 0.2f

internal fun barFadeOut(t: Float): Float = (1f - t / OUT_BY).coerceIn(0f, 1f)
internal fun barFadeIn(t: Float): Float = ((t - IN_FROM) / (1f - IN_FROM)).coerceIn(0f, 1f)

/** A frame this soon after the last counts as the screen running smoothly again. */
private const val STEADY_GAP_NS = 24_000_000L
private const val STEADY_FRAMES = 2
private const val SETTLE_MAX_NS = 400_000_000L

/**
 * Returns once frames come steadily again. A tab switched to builds its document in the same
 * moment as its bar, and a glide started then loses its first part to those slow frames; held at
 * the old places until they pass, the buttons glide the whole way.
 */
private suspend fun steadyFrames() {
    var last = withFrameNanos { it }
    var steady = 0
    var waited = 0L
    while (steady < STEADY_FRAMES && waited < SETTLE_MAX_NS) {
        val now = withFrameNanos { it }
        val gap = now - last
        waited += gap
        last = now
        steady = if (gap < STEADY_GAP_NS) steady + 1 else 0
    }
}

/** Runs the change of bars over [content], coordinating pieces across lead, scrolling tools, and tail. */
@Composable
internal fun BarGlideHost(vertical: Boolean, content: @Composable () -> Unit) {
    val glide = LocalBarGlide.current
    val turn = remember(glide, vertical) { glide?.next(vertical) }
    if (turn == null) {
        content()
        return
    }
    LaunchedEffect(turn) { turn.run() }
    val running by remember(turn) { derivedStateOf { turn.progress.value < 1f } }
    Box(Modifier.clipToBounds().onPlaced { turn.hostCoords = it }) {
        CompositionLocalProvider(LocalBarTurn provides turn) {
            content()
            if (running) LeavingPieces(turn)
        }
    }
}

/** The last bar's pieces this one lacks, fading where they stood. Takes no room, touch or semantics. */
@Composable
private fun LeavingPieces(turn: BarTurn) {
    val leaving = remember(turn) { turn.before.filterKeys { !turn.has(it) }.toList() }
    if (leaving.isEmpty()) return
    Layout(
        modifier = Modifier.zIndex(-1f).clearAndSetSemantics {},
        content = { leaving.forEach { (id, piece) -> key(id) { Box { piece.ghost() } } } },
    ) { measurables, _ ->
        val placeables = measurables.map { it.measure(Constraints()) }
        layout(0, 0) {
            placeables.forEachIndexed { i, p ->
                val at = leaving[i].second.at
                p.placeWithLayer(at.x.toInt(), at.y.toInt()) { fade(barFadeOut(turn.progress.value)) }
            }
        }
    }
}

private fun GraphicsLayerScope.fade(shown: Float) {
    alpha = shown
    scaleX = FADED_SCALE + (1f - FADED_SCALE) * shown
    scaleY = scaleX
}

/** One toolbar item, gliding as a unit; the colours glide swatch by swatch, so they place themselves. */
@Composable
internal fun GlideSlot(item: ToolbarItem, ghost: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    if (item == ToolbarItem.COLORS) content() else GlidePiece(item.id, ghost, content)
}

/**
 * A piece of the bar, known by [key] from one bar to the next.
 * Pass a lightweight, session-free [ghost] when [content] captures an [InkEditor] or session so
 * outgoing fade-out pieces never keep closed sessions alive.
 */
@Composable
internal fun GlidePiece(key: String, ghost: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    val turn = LocalBarTurn.current
    if (turn == null) {
        Box { content() }
        return
    }
    turn.enter(key, ghost ?: content)
    DisposableEffect(turn, key) { onDispose { turn.leave(key) } }
    Box(
        Modifier.layout { measurable, constraints ->
            val p = measurable.measure(constraints)
            layout(p.width, p.height) {
                val coords = coordinates
                val host = turn.hostCoords
                val at = when {
                    coords != null && coords.isAttached && host != null && host.isAttached ->
                        host.localPositionOf(coords, Offset.Zero)
                    coords != null && coords.isAttached -> coords.positionInParent()
                    else -> null
                }
                if (at != null) turn.place(key, at)
                p.placeWithLayer(0, 0) {
                    val t = turn.progress.value
                    if (t < 1f && at != null) {
                        val shift = turn.shift(key, at, t)
                        translationX = shift.x
                        translationY = shift.y
                        if (key !in turn.before) fade(barFadeIn(t))
                    }
                }
            }
        },
    ) { content() }
}
