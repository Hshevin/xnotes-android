package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.zIndex
import com.xnotes.core.tools.ToolbarItem
import kotlin.math.roundToInt

/**
 * Remembers one bar across its being rebuilt: switching between a note and a canvas swaps the whole
 * toolbar, and a button both bars have glides from its old place to its new one, one only the new
 * bar has fades in, and one only the old bar had fades out where it stood.
 */
internal class BarGlide {
    private var bar: BarTurn? = null

    /** The bar that takes over from the last one; a bar turned the other way starts afresh. */
    fun next(vertical: Boolean, floating: Boolean = false): BarTurn {
        val old = bar?.takeIf { it.vertical == vertical }
        val priorExtent = old?.takeIf { it.floating == floating }?.standingExtent()
        val priorScroll = old?.currentScroll() ?: 0
        return BarTurn(vertical, floating, old?.standing().orEmpty(), priorExtent, priorScroll).also { bar = it }
    }

    /** Clears remembered positions (e.g. after returning to Home) so the next document opens cleanly. */
    fun clear() {
        bar = null
    }
}

/** One piece as the bar before left it: where it was seen in root coordinates, whether it was visible, and a session-free snapshot to draw while fading. */
internal class BarPiece(val at: Offset, val ghost: @Composable () -> Unit, val visible: Boolean = true)

/** One bar's time on screen, from taking over from the pieces [before] it until the next takes over. */
internal class BarTurn(
    val vertical: Boolean,
    val floating: Boolean = false,
    before: Map<String, BarPiece>,
    beforeExtent: Float? = null,
    val beforeScroll: Int = 0,
) {
    /** What the last bar left; let go once the change is over. */
    var before: Map<String, BarPiece> = before
        private set

    /** The last floating pill's extent along its main axis; null when docked or first shown. */
    var beforeExtent: Float? = beforeExtent
        private set

    /** This bar's natural extent along its main axis, recorded during layout. */
    var extent: Float? = null

    /** Root bounds of the scrolling tools viewport, used to skip ghosts for pieces scrolled completely off-screen. */
    var viewport: Rect? = null

    /** 0 while the last bar still stands, 1 once this one does. One clock, so every button keeps step. */
    val progress = Animatable(if (before.isEmpty()) 1f else 0f)

    private val places = HashMap<String, Offset>()
    private val sizes = HashMap<String, Offset>()
    private val scrolledKeys = HashSet<String>()
    private val ghosts = HashMap<String, @Composable () -> Unit>()
    private val gone = HashSet<String>()
    private var scrollReader: (() -> Int)? = null
    private var savedScroll: Int = beforeScroll

    fun bindScroll(read: () -> Int) {
        scrollReader = read
    }

    fun unbindScroll() {
        savedScroll = scrollReader?.invoke() ?: savedScroll
        scrollReader = null
    }

    fun currentScroll(): Int = scrollReader?.invoke() ?: savedScroll

    private fun scrollOffset(): Offset {
        val s = currentScroll().toFloat()
        return if (vertical) Offset(0f, s) else Offset(s, 0f)
    }

    fun has(key: String) = key in ghosts

    fun enter(key: String, ghost: @Composable () -> Unit) {
        ghosts[key] = ghost
        gone -= key
    }

    fun leave(key: String) {
        gone += key
    }

    fun place(key: String, at: Offset, size: Offset = Offset.Zero, scrolled: Boolean = false) {
        places[key] = if (scrolled) at + scrollOffset() else at
        if (scrolled) scrolledKeys += key else scrolledKeys -= key
        if (size != Offset.Zero) sizes[key] = size
    }

    /** How far from [at] the piece is drawn at [t]. */
    fun shift(key: String, at: Offset, t: Float): Offset =
        before[key]?.let { (it.at - at) * (1f - GLIDE_EASING.transform(t)) } ?: Offset.Zero

    /** Floating pill extent at [t], gliding smoothly from [beforeExtent] to [target] on the same clock. */
    fun animatedExtent(target: Float, t: Float): Float {
        val from = beforeExtent ?: return target
        if (t >= 1f) return target
        val e = GLIDE_EASING.transform(t)
        return from + (target - from) * e
    }

    /** Live extent right now, mid-glide included, so a rapid switch reverses seamlessly. */
    fun standingExtent(): Float? = extent?.let { animatedExtent(it, progress.value) }

    /** Pieces where they are seen now, mid-glide included. One taken off a bar that stayed is not among them. */
    fun standing(): Map<String, BarPiece> {
        val whole = gone.containsAll(ghosts.keys)
        val clip = viewport
        val scrolled = scrollOffset()
        return ghosts.filterKeys { it in places && (whole || it !in gone) }.mapValues { (key, ghost) ->
            val at = if (key in scrolledKeys) places.getValue(key) - scrolled else places.getValue(key)
            val drawn = at + shift(key, at, progress.value)
            val sz = sizes[key]
            val visible = clip == null || sz == null ||
                (drawn.x + sz.x > clip.left + 1f && drawn.x < clip.right - 1f && drawn.y + sz.y > clip.top + 1f && drawn.y < clip.bottom - 1f)
            BarPiece(drawn, ghost, visible)
        }
    }

    suspend fun run() {
        if (progress.value == 1f) return
        steadyFrames()
        var last = withFrameNanos { it }
        var elapsed = 0L
        while (elapsed < GLIDE_DURATION_NS) {
            val now = withFrameNanos { it }
            elapsed = barGlideNextElapsed(elapsed, now - last, GLIDE_DURATION_NS)
            last = now
            progress.snapTo((elapsed.toFloat() / GLIDE_DURATION_NS.toFloat()).coerceIn(0f, 1f))
        }
        progress.snapTo(1f)
        before = emptyMap()
        beforeExtent = null
    }
}

/** The glide memory of the bar being drawn; none, and buttons just stand where they are placed. */
internal val LocalBarGlide = staticCompositionLocalOf<BarGlide?> { null }

private val LocalBarTurn = staticCompositionLocalOf<BarTurn?> { null }

internal val LocalBarScrolled = compositionLocalOf { false }

/** Scroll state for the bar's tools strip, carried over across note/canvas switches on the same axis. */
@Composable
internal fun rememberBarScrollState(vertical: Boolean): ScrollState {
    val turn = LocalBarTurn.current
    val scroll = remember(turn, vertical) {
        ScrollState(initial = turn?.beforeScroll ?: 0).also { state -> turn?.bindScroll { state.value } }
    }
    if (turn != null) DisposableEffect(turn, scroll) { onDispose { turn.unbindScroll() } }
    return scroll
}

private const val GLIDE_MS = 340
private const val GLIDE_DURATION_NS = GLIDE_MS * 1_000_000L
private const val MAX_FRAME_STEP_NS = 24_000_000L
private val GLIDE_EASING = CubicBezierEasing(0.22f, 0.8f, 0.25f, 1f)
private const val FADED_SCALE = 0.72f

/** Old buttons are gone by here and new ones come from here on, so the two hardly show through each other. */
private const val OUT_BY = 0.55f
private const val IN_FROM = 0.22f

internal fun barFadeOut(t: Float): Float = (1f - t / OUT_BY).coerceIn(0f, 1f)
internal fun barFadeIn(t: Float): Float = ((t - IN_FROM) / (1f - IN_FROM)).coerceIn(0f, 1f)

/** Advances glide elapsed time with a per-frame cap so a main-thread document draw hitch never swallows the animation. */
internal fun barGlideNextElapsed(elapsedNs: Long, frameDeltaNs: Long, durationNs: Long = GLIDE_DURATION_NS): Long =
    (elapsedNs + frameDeltaNs.coerceIn(0L, MAX_FRAME_STEP_NS)).coerceAtMost(durationNs)

/** A frame this soon after the last counts as the screen running smoothly again. */
private const val STEADY_GAP_NS = 24_000_000L
private const val STEADY_FRAMES = 3
private const val SETTLE_MAX_NS = 450_000_000L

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

/**
 * Starts one [BarTurn] for a bar rebuild and provides it to both the floating pill's border
 * ([glidePillExtent]) and every [GlidePiece] inside. Place [BarGlideLeaving] inside the bar's
 * scrolling row/column so outgoing pieces share the exact same clip bounds.
 */
@Composable
internal fun BarGlideScope(vertical: Boolean, floating: Boolean, content: @Composable () -> Unit) {
    val glide = LocalBarGlide.current
    val turn = remember(glide, vertical, floating) { glide?.next(vertical, floating) }
    if (turn == null) {
        content()
        return
    }
    LaunchedEffect(turn) { turn.run() }
    CompositionLocalProvider(LocalBarTurn provides turn, content = content)
}

/**
 * Animates a floating pill's outer extent along the bar axis in lockstep with [BarTurn.progress],
 * placing its child centered so the child's root coordinates stay stationary throughout the glide.
 */
internal fun Modifier.glidePillExtent(vertical: Boolean): Modifier = composed {
    val turn = LocalBarTurn.current ?: return@composed this
    layout { measurable, constraints ->
        val p = measurable.measure(constraints)
        val target = if (vertical) p.height else p.width
        turn.extent = target.toFloat()
        val animated = turn.animatedExtent(target.toFloat(), turn.progress.value).roundToInt()
        if (vertical) {
            val h = animated.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(p.width, h) { p.place(0, (h - p.height) / 2) }
        } else {
            val w = animated.coerceIn(constraints.minWidth, constraints.maxWidth)
            layout(w, p.height) { p.place((w - p.width) / 2, 0) }
        }
    }
}

/** Records the scrolling viewport's root bounds on the active [BarTurn]. */
internal fun Modifier.barGlideViewport(): Modifier = composed {
    val turn = LocalBarTurn.current ?: return@composed this
    onGloballyPositioned { if (it.isAttached) turn.viewport = it.boundsInRoot() }
}

/** Renders leaving pieces from the previous bar. */
@Composable
internal fun BarGlideLeaving() {
    val turn = LocalBarTurn.current ?: return
    val running by remember(turn) { derivedStateOf { turn.progress.value < 1f } }
    if (running) LeavingPieces(turn)
}

/** The last bar's pieces this one lacks, fading where they stood. Takes no room, touch or semantics. */
@Composable
private fun LeavingPieces(turn: BarTurn) {
    val leaving = remember(turn) { turn.before.filter { (key, piece) -> piece.visible && !turn.has(key) }.toList() }
    if (leaving.isEmpty()) return
    Layout(
        modifier = Modifier.zIndex(-1f).clearAndSetSemantics {}.pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
        },
        content = { leaving.forEach { (id, piece) -> key(id) { Box { piece.ghost() } } } },
    ) { measurables, _ ->
        val placeables = measurables.map { it.measure(Constraints()) }
        layout(0, 0) {
            val coords = coordinates
            val origin = if (coords != null && coords.isAttached) coords.positionInRoot() else Offset.Zero
            placeables.forEachIndexed { i, p ->
                val at = leaving[i].second.at - origin
                p.placeWithLayer(at.x.roundToInt(), at.y.roundToInt()) { fade(barFadeOut(turn.progress.value)) }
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
    val scrolled = LocalBarScrolled.current
    turn.enter(key, ghost ?: content)
    DisposableEffect(turn, key) { onDispose { turn.leave(key) } }
    Box(
        Modifier.layout { measurable, constraints ->
            val p = measurable.measure(constraints)
            layout(p.width, p.height) {
                val coords = coordinates
                val at = if (coords != null && coords.isAttached) coords.positionInRoot() else null
                if (at != null) turn.place(key, at, Offset(p.width.toFloat(), p.height.toFloat()), scrolled)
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
