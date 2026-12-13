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
import kotlin.math.sign

/**
 * Pure hyperbolic rubber-band math (matching UIKit UIScrollView resistance) for scrollable bars:
 * smooth resistance while dragging past a bound and exact inverse mapping so grabbing mid-spring
 * resumes continuously with no jump.
 */
internal object OverscrollMath {
    const val MAX_PULL_DP = 120f
    const val RESISTANCE = 0.55f
    const val SETTLE_THRESHOLD_PX = 0.5f
    const val INTERACTION_THRESHOLD_PX = 2f
    const val SPRING_DAMPING = 0.92f
    const val SPRING_STIFFNESS = 180f
    const val OUTWARD_VELOCITY_SCALE = 0.15f
    const val MAX_OUTWARD_VELOCITY_PX = 220f
    const val MAX_INWARD_VELOCITY_PX = 450f
    const val EDGE_FLING_THRESHOLD_PX = 120f
    const val EDGE_FLING_SCALE = 0.35f
    const val MAX_EDGE_IMPULSE_PX = 750f

    fun rubberBand(rawPullPx: Float, maxPullPx: Float): Float {
        if (rawPullPx == 0f || maxPullPx <= 0f) return 0f
        val mag = abs(rawPullPx)
        val scaled = mag * RESISTANCE
        return sign(rawPullPx) * (maxPullPx * scaled) / (maxPullPx + scaled)
    }

    fun inverseRubberBand(visualPx: Float, maxPullPx: Float): Float {
        if (visualPx == 0f || maxPullPx <= 0f) return 0f
        val clamped = abs(visualPx).coerceAtMost(maxPullPx * 0.98f)
        val mag = (maxPullPx * clamped) / (RESISTANCE * (maxPullPx - clamped))
        return sign(visualPx) * mag
    }

    /** Computes a bounded initial spring velocity on release so outward momentum glides smoothly instead of hitting a clamp. */
    fun releaseVelocity(visualOffset: Float, axisVelocity: Float): Float {
        if (axisVelocity == 0f || visualOffset == 0f) return 0f
        return if (sign(axisVelocity) == sign(visualOffset)) {
            (axisVelocity * OUTWARD_VELOCITY_SCALE).coerceIn(-MAX_OUTWARD_VELOCITY_PX, MAX_OUTWARD_VELOCITY_PX)
        } else {
            axisVelocity.coerceIn(-MAX_INWARD_VELOCITY_PX, MAX_INWARD_VELOCITY_PX)
        }
    }
}

/**
 * Smooth elastic overscroll for horizontal and vertical toolbars. Both normal releases, flings into
 * a bound, and cancelled drags share one spring job so there is never a snap, clamp freeze, or
 * competing coroutine when gliding back to zero.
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
        get() = abs(visualOffset) > OverscrollMath.INTERACTION_THRESHOLD_PX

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
            val initialVel = OverscrollMath.releaseVelocity(visualOffset, axisVel)
            launchSettle(initialVel).join()
            return
        }
        val consumed = performFling(velocity)
        val remaining = axisVel - axis(consumed)
        if (abs(remaining) > OverscrollMath.EDGE_FLING_THRESHOLD_PX) {
            val impulse = (remaining * OverscrollMath.EDGE_FLING_SCALE)
                .coerceIn(-OverscrollMath.MAX_EDGE_IMPULSE_PX, OverscrollMath.MAX_EDGE_IMPULSE_PX)
            launchSettle(impulse).join()
        } else if (abs(visualOffset) > OverscrollMath.SETTLE_THRESHOLD_PX) {
            launchSettle(0f).join()
        }
    }

    /** Guard for cancelled gestures that end scrolling without invoking [applyToFling]. */
    fun ensureSettled() {
        if (abs(visualOffset) <= OverscrollMath.SETTLE_THRESHOLD_PX || settleJob?.isActive == true) return
        launchSettle(0f)
    }

    private fun launchSettle(initialVelocity: Float): Job {
        settleJob?.cancel()
        lateinit var job: Job
        job = scope.launch {
            val anim = Animatable(visualOffset)
            try {
                anim.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = OverscrollMath.SPRING_DAMPING,
                        stiffness = OverscrollMath.SPRING_STIFFNESS,
                        visibilityThreshold = OverscrollMath.SETTLE_THRESHOLD_PX,
                    ),
                    initialVelocity = initialVelocity,
                ) {
                    visualOffset = value
                    rawPull = OverscrollMath.inverseRubberBand(value, maxPullPx)
                }
                visualOffset = 0f
                rawPull = 0f
            } catch (cancelled: CancellationException) {
                // Preserve the live mid-spring visualOffset so an immediate re-grab feels continuous.
                rawPull = OverscrollMath.inverseRubberBand(visualOffset, maxPullPx)
                throw cancelled
            } finally {
                if (settleJob === job) settleJob = null
            }
        }
        settleJob = job
        return job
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
