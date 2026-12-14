@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.model.Stroke
import com.xnotes.edit.PagedStrokeCapture
import kotlinx.cinterop.ObjCAction
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSTimer
import platform.QuartzCore.CADisplayLink
import platform.darwin.NSObject

private const val HOLD_SECONDS = 1.0
private const val FADE_SECONDS = 0.5

/** Disappearing ink: strokes held off the page and out of undo, which fade together once the pen rests. */
internal class FadingInk(private val writing: () -> Boolean, private val redraw: () -> Unit) : NSObject() {
    private val held = mutableListOf<PagedStrokeCapture.Segment>()
    val strokes: List<PagedStrokeCapture.Segment> get() = held
    var alpha = 1.0; private set
    private var timer: NSTimer? = null
    private var link: CADisplayLink? = null
    private var startedAt = 0.0

    fun hold(segments: List<PagedStrokeCapture.Segment>) {
        if (segments.isEmpty()) return
        held += segments
        rest()
    }

    /** The pen is down or just up: the batch shows solid again and waits the whole hold from here. */
    fun rest() {
        if (held.isEmpty()) return
        stop()
        alpha = 1.0
        timer = NSTimer.scheduledTimerWithTimeInterval(HOLD_SECONDS, repeats = false) {
            timer = null
            if (writing()) rest() else {
                startedAt = 0.0
                link = CADisplayLink.displayLinkWithTarget(this, NSSelectorFromString("fade:")).also {
                    it.addToRunLoop(NSRunLoop.mainRunLoop, NSRunLoopCommonModes)
                }
            }
        }
        redraw()
    }

    @ObjCAction fun fade(sender: CADisplayLink) {
        if (sender != link) return
        if (startedAt == 0.0) startedAt = sender.timestamp
        val left = 1.0 - ((sender.timestamp - startedAt) / FADE_SECONDS).coerceIn(0.0, 1.0)
        alpha = left * left
        if (left <= 0.0) clear() else redraw()
    }

    fun clear() {
        stop()
        alpha = 1.0
        if (held.isEmpty()) return
        held.clear()
        redraw()
    }

    private fun stop() {
        timer?.invalidate(); timer = null
        link?.invalidate(); link = null
    }
}
