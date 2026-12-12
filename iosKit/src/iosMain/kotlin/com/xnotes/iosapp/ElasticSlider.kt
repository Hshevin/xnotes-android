package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign

/**
 * Pure rubber-band and overshoot math shared by all draggable sliders and scrubbers so dragging
 * past the minimum, maximum, or an internal constraint stretches smoothly and springs back on release.
 */
internal object SliderSpringMath {
    const val MAX_OVERSHOOT_DP: Float = 9f
    const val RESISTANCE: Float = 0.42f
    const val TRACK_STRETCH_RATIO: Float = 0.45f
    const val SPRING_DAMPING: Float = 0.68f
    const val SPRING_STIFFNESS: Float = 380f

    /** Unclamped normalized position along `[leftPx, rightPx]`. */
    fun rawFraction(xPx: Float, leftPx: Float, rightPx: Float): Float {
        val span = rightPx - leftPx
        if (span <= 1e-3f) return 0f
        return (xPx - leftPx) / span
    }

    /** Asymptotic rubber-band displacement in px: monotonic, smooth, strictly bounded by `maxOvershootPx`. */
    fun rubberBandPx(excessPx: Float, maxOvershootPx: Float): Float {
        if (excessPx == 0f || maxOvershootPx <= 0f) return 0f
        val magnitude = abs(excessPx)
        val damped = maxOvershootPx * (1f - exp(-(magnitude * RESISTANCE) / maxOvershootPx))
        return sign(excessPx) * damped
    }

    /**
     * Visual overshoot strictly past the physical track ends `[leftPx, rightPx]`. Always zero
     * while the pointer stays within the track so discrete step quantization never jitters the rail.
     */
    fun endOvershootPx(
        xPx: Float,
        leftPx: Float,
        rightPx: Float,
        maxOvershootPx: Float,
    ): Float {
        val excess = when {
            xPx < leftPx -> xPx - leftPx
            xPx > rightPx -> xPx - rightPx
            else -> 0f
        }
        return rubberBandPx(excess, maxOvershootPx)
    }

    /**
     * Computes visual thumb overshoot in px given the raw pointer [xPx] and the settled
     * [clampedFraction] along `[leftPx, rightPx]`. Handles dragging past the track ends as well as
     * hitting a dynamic internal limit while ignoring normal discrete-step rounding within [stepPx].
     */
    fun overshootPx(
        xPx: Float,
        clampedFraction: Float,
        leftPx: Float,
        rightPx: Float,
        maxOvershootPx: Float,
        stepPx: Float = 0f,
    ): Float {
        if (xPx < leftPx) return rubberBandPx(xPx - leftPx, maxOvershootPx)
        if (xPx > rightPx) return rubberBandPx(xPx - rightPx, maxOvershootPx)
        val settledX = leftPx + (rightPx - leftPx) * clampedFraction.coerceIn(0f, 1f)
        val rawExcess = xPx - settledX
        val excess = if (stepPx > 0f) {
            val mag = abs(rawExcess)
            if (mag <= stepPx) 0f else sign(rawExcess) * (mag - stepPx)
        } else {
            rawExcess
        }
        return rubberBandPx(excess, maxOvershootPx)
    }

    /** Track end offset in px so the rail itself stretches gently with the thumb during overshoot. */
    fun trackExtensionPx(overshootPx: Float): Float = overshootPx * TRACK_STRETCH_RATIO
}

internal fun sliderReleaseSpring() = spring<Float>(
    dampingRatio = SliderSpringMath.SPRING_DAMPING,
    stiffness = SliderSpringMath.SPRING_STIFFNESS,
)

/**
 * Monochrome slider track with smooth elastic overshoot when dragged past either end (or past a
 * dynamic value cap) and a natural spring-back animation upon release or tap.
 */
@Composable
internal fun ElasticSliderTrack(
    fraction: Float,
    trackColor: Color,
    activeColor: Color,
    thumbColor: Color,
    contentDesc: String,
    stateDesc: String,
    rangeInfo: ProgressBarRangeInfo,
    onSetProgress: (Float) -> Boolean,
    onDragFraction: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    knobDiameter: Dp = MenuSize.knob,
    trackThickness: Dp = MenuSize.track,
    onCommitFraction: ((Float) -> Unit)? = null,
    onDraggingChanged: ((Boolean) -> Unit)? = null,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    val latestDrag by rememberUpdatedState(onDragFraction)
    val latestCommit by rememberUpdatedState(onCommitFraction)
    val latestDragging by rememberUpdatedState(onDraggingChanged)
    val latestSetProgress by rememberUpdatedState(onSetProgress)
    val density = LocalDensity.current
    val maxOvershootPx = with(density) { SliderSpringMath.MAX_OVERSHOOT_DP.dp.toPx() }
    val knobRadiusPx = with(density) { (knobDiameter / 2).toPx() }

    val animFraction = remember { Animatable(clamped) }
    val animOvershootPx = remember { Animatable(0f) }
    val animEndOvershootPx = remember { Animatable(0f) }
    var dragging by remember { mutableStateOf(false) }
    var movedDuringDrag by remember { mutableStateOf(false) }
    var rawPointerX by remember { mutableStateOf<Float?>(null) }
    var trackLeftPx by remember { mutableFloatStateOf(0f) }
    var trackRightPx by remember { mutableFloatStateOf(1f) }

    // Reactive visual sync: snaps 1:1 while actively dragging (with smooth rubber-band overshoot past limits),
    // and springs naturally back to the resting limit upon release or tap.
    LaunchedEffect(clamped, dragging, movedDuringDrag, rawPointerX, rangeInfo.steps) {
        val x = rawPointerX
        if (dragging && x != null) {
            val stepPx = if (rangeInfo.steps > 0) (trackRightPx - trackLeftPx) / (rangeInfo.steps + 1) else 0f
            val overshoot = SliderSpringMath.overshootPx(x, clamped, trackLeftPx, trackRightPx, maxOvershootPx, stepPx)
            val endOvershoot = SliderSpringMath.endOvershootPx(x, trackLeftPx, trackRightPx, maxOvershootPx)
            if (movedDuringDrag) {
                animFraction.snapTo(clamped)
                animOvershootPx.snapTo(overshoot)
                animEndOvershootPx.snapTo(endOvershoot)
            } else {
                // Initial tap down: glide smoothly to the tapped point instead of teleporting.
                launch { animFraction.animateTo(clamped, animationSpec = sliderReleaseSpring()) }
                launch { animOvershootPx.animateTo(overshoot, animationSpec = sliderReleaseSpring()) }
                launch { animEndOvershootPx.animateTo(endOvershoot, animationSpec = sliderReleaseSpring()) }
            }
        } else {
            launch {
                if (abs(animOvershootPx.value) > 0.05f) {
                    animOvershootPx.animateTo(0f, animationSpec = sliderReleaseSpring())
                } else {
                    animOvershootPx.snapTo(0f)
                }
            }
            launch {
                if (abs(animEndOvershootPx.value) > 0.05f) {
                    animEndOvershootPx.animateTo(0f, animationSpec = sliderReleaseSpring())
                } else {
                    animEndOvershootPx.snapTo(0f)
                }
            }
            launch {
                if (abs(animFraction.value - clamped) > 1e-4f) {
                    animFraction.animateTo(clamped, animationSpec = sliderReleaseSpring())
                } else {
                    animFraction.snapTo(clamped)
                }
            }
        }
    }

    Box(
        modifier
            .height(MinTouchTarget)
            .pointerInput(enabled, maxOvershootPx, knobRadiusPx) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val leftPx = knobRadiusPx
                    val rightPx = (size.width - knobRadiusPx).coerceAtLeast(leftPx + 1f)
                    trackLeftPx = leftPx
                    trackRightPx = rightPx

                    fun updateAt(xPx: Float): Float {
                        rawPointerX = xPx
                        val nextClamped = SliderSpringMath.rawFraction(xPx, leftPx, rightPx).coerceIn(0f, 1f)
                        latestDrag(nextClamped)
                        return nextClamped
                    }

                    down.consume()
                    movedDuringDrag = false
                    dragging = true
                    latestDragging?.invoke(true)
                    var lastClamped = updateAt(down.position.x)
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                            movedDuringDrag = true
                            lastClamped = updateAt(change.position.x)
                        }
                    } finally {
                        dragging = false
                        movedDuringDrag = false
                        rawPointerX = null
                        latestDragging?.invoke(false)
                        latestCommit?.invoke(lastClamped)
                    }
                }
            }
            .semantics {
                contentDescription = contentDesc
                stateDescription = stateDesc
                progressBarRangeInfo = rangeInfo
                setProgress { latestSetProgress(it) }
            }
            .drawBehind {
                val y = size.height / 2f
                val knob = knobDiameter.toPx() / 2f
                val left = knob
                val right = (size.width - knob).coerceAtLeast(left)
                val overshoot = animOvershootPx.value
                val trackExt = SliderSpringMath.trackExtensionPx(animEndOvershootPx.value)
                val railLeft = left + trackExt.coerceAtMost(0f)
                val railRight = right + trackExt.coerceAtLeast(0f)
                val baseX = left + (right - left) * animFraction.value.coerceIn(0f, 1f)
                val thumbX = baseX + overshoot
                val stroke = trackThickness.toPx()

                drawLine(trackColor, Offset(railLeft, y), Offset(railRight, y), stroke, StrokeCap.Round)
                drawLine(activeColor, Offset(railLeft, y), Offset(thumbX, y), stroke, StrokeCap.Round)
                drawCircle(thumbColor, knob, Offset(thumbX, y))
            },
    )
}
