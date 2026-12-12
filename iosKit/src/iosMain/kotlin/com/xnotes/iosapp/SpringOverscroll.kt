package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sign

/**
 * Pure rubber-band math for scrollable bars: asymptotic resistance while dragging past a bound
 * and exact inverse mapping so grabbing mid-spring resumes smoothly with no jump.
 */
internal object OverscrollMath {
    const val MAX_PULL_DP = 56f
    const val RESISTANCE = 0.55f
    const val SETTLE_THRESHOLD_PX = 0.25f
    const val SPRING_DAMPING = 0.86f
    const val SPRING_STIFFNESS = 340f
    const val MAX_RELEASE_VELOCITY_PX = 900f
    const val EDGE_FLING_THRESHOLD_PX = 160f
    const val EDGE_FLING_SCALE = 0.32f

    fun rubberBand(rawPullPx: Float, maxPullPx: Float): Float {
        if (rawPullPx == 0f || maxPullPx <= 0f) return 0f
        val mag = abs(rawPullPx)
        return sign(rawPullPx) * maxPullPx * (1f - exp(-(mag * RESISTANCE) / maxPullPx))
    }

    fun inverseRubberBand(visualPx: Float, maxPullPx: Float): Float {
        if (visualPx == 0f || maxPullPx <= 0f) return 0f
        val clamped = abs(visualPx).coerceAtMost(maxPullPx * 0.99f)
        val mag = -(maxPullPx / RESISTANCE) * ln(1f - clamped / maxPullPx)
        return sign(visualPx) * mag
    }
}

/**
 * Smooth elastic overscroll for horizontal and vertical toolbars. Unlike Compose Multiplatform's
 * default Cupertino overscroll, slow releases and cancelled drags past the limit always glide back
 * to zero with a spring instead of snapping abruptly.
 */
internal class SpringOverscrollEffect(
    private val vertical: Boolean,
    private val maxPullPx: Float,
    private val scope: CoroutineScope,
) : OverscrollEffect {
    var visualOffset by mutableFloatStateOf(0f)
        private set
    private var rawPull = 0f
    private var settleJob: Job? = null

    override val isInProgress: Boolean
        get() = abs(visualOffset) > OverscrollMath.SETTLE_THRESHOLD_PX || settleJob?.isActive == true

    override val node: DelegatableNode = object : Modifier.Node(), LayoutModifierNode {
        override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
            val placeable = measurable.measure(constraints)
            return layout(placeable.width, placeable.height) {
                placeable.placeWithLayer(0, 0) {
                    val shift = visualOffset
                    if (shift != 0f) {
                        if (vertical) translationY = shift else translationX = shift
                    }
                }
            }
        }
    }

    private fun axis(offset: Offset): Float = if (vertical) offset.y else offset.x
    private fun toOffset(delta: Float): Offset = if (vertical) Offset(0f, delta) else Offset(delta, 0f)
    private fun axis(velocity: Velocity): Float = if (vertical) velocity.y else velocity.x

    override fun applyToScroll(
        delta: Offset,
        source: NestedScrollSource,
        performScroll: (Offset) -> Offset,
    ): Offset {
        val axisDelta = axis(delta)
        if (axisDelta == 0f) return performScroll(delta)

        if (source == NestedScrollSource.UserInput && settleJob?.isActive == true) {
            settleJob?.cancel()
            settleJob = null
            rawPull = OverscrollMath.inverseRubberBand(visualOffset, maxPullPx)
        }

        // Dragging back from overscroll unwinds the pull before scrolling the bar's content.
        if (source == NestedScrollSource.UserInput && abs(visualOffset) > OverscrollMath.SETTLE_THRESHOLD_PX && sign(axisDelta) != sign(visualOffset)) {
            val nextRaw = rawPull + axisDelta
            if (nextRaw != 0f && sign(nextRaw) == sign(rawPull)) {
                rawPull = nextRaw
                visualOffset = OverscrollMath.rubberBand(rawPull, maxPullPx)
                return delta
            }
            val consumedByUnwind = -rawPull
            rawPull = 0f
            visualOffset = 0f
            val leftover = axisDelta - consumedByUnwind
            val scrollConsumed = if (leftover != 0f) performScroll(toOffset(leftover)) else Offset.Zero
            return toOffset(consumedByUnwind) + scrollConsumed
        }

        val consumed = performScroll(delta)
        val unconsumed = axisDelta - axis(consumed)
        if (source == NestedScrollSource.UserInput && abs(unconsumed) > 0.01f) {
            rawPull += unconsumed
            visualOffset = OverscrollMath.rubberBand(rawPull, maxPullPx)
            return delta
        }
        return consumed
    }

    override suspend fun applyToFling(
        velocity: Velocity,
        performFling: suspend (Velocity) -> Velocity,
    ) {
        val axisVel = axis(velocity)
        if (abs(visualOffset) > OverscrollMath.SETTLE_THRESHOLD_PX) {
            val clampedVel = axisVel.coerceIn(-OverscrollMath.MAX_RELEASE_VELOCITY_PX, OverscrollMath.MAX_RELEASE_VELOCITY_PX)
            animateBack(clampedVel)
            return
        }
        val consumed = performFling(velocity)
        val remaining = axisVel - axis(consumed)
        if (abs(remaining) > OverscrollMath.EDGE_FLING_THRESHOLD_PX) {
            val impulse = (remaining * OverscrollMath.EDGE_FLING_SCALE)
                .coerceIn(-OverscrollMath.MAX_RELEASE_VELOCITY_PX, OverscrollMath.MAX_RELEASE_VELOCITY_PX)
            animateBack(impulse)
        } else if (abs(visualOffset) > OverscrollMath.SETTLE_THRESHOLD_PX) {
            animateBack(0f)
        }
    }

    /** Guard for cancelled gestures that end scrolling without invoking [applyToFling]. */
    fun ensureSettled() {
        if (abs(visualOffset) <= OverscrollMath.SETTLE_THRESHOLD_PX || settleJob?.isActive == true) return
        settleJob = scope.launch {
            try {
                animateBack(0f)
            } finally {
                settleJob = null
            }
        }
    }

    private suspend fun animateBack(initialVelocity: Float) {
        settleJob?.cancel()
        val anim = Animatable(visualOffset)
        try {
            anim.animateTo(
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = OverscrollMath.SPRING_DAMPING,
                    stiffness = OverscrollMath.SPRING_STIFFNESS,
                ),
                initialVelocity = initialVelocity,
            ) {
                val bounded = value.coerceIn(-maxPullPx, maxPullPx)
                visualOffset = bounded
                rawPull = OverscrollMath.inverseRubberBand(bounded, maxPullPx)
            }
            visualOffset = 0f
            rawPull = 0f
        } catch (cancelled: CancellationException) {
            // Preserve the live mid-spring visualOffset so an immediate re-grab feels continuous.
            rawPull = OverscrollMath.inverseRubberBand(visualOffset, maxPullPx)
            throw cancelled
        }
    }
}

@Composable
internal fun rememberSpringOverscrollEffect(vertical: Boolean, scrollState: ScrollState): SpringOverscrollEffect {
    val maxPullPx = with(LocalDensity.current) { OverscrollMath.MAX_PULL_DP.dp.toPx() }
    val scope = rememberCoroutineScope()
    val effect = remember(vertical, maxPullPx, scope) { SpringOverscrollEffect(vertical, maxPullPx, scope) }
    LaunchedEffect(scrollState.isScrollInProgress, effect) {
        if (!scrollState.isScrollInProgress) effect.ensureSettled()
    }
    return effect
}
