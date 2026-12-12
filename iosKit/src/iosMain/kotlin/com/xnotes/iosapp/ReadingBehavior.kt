package com.xnotes.iosapp

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.xnotes.core.geometry.Pt
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.*
import kotlin.math.exp

internal class ScrollStep(val offset: Pt, val remaining: Pt)

/** Integrate exponential deceleration over real frame time, independent of display refresh rate. */
internal fun coastStep(velocity: Pt, seconds: Double): ScrollStep {
    val decay = exp(-2.0 * seconds)
    return ScrollStep(velocity * ((1.0 - decay) / 2.0), velocity * decay)
}

/** Restore the application's previous idle timer setting when the last owner releases it. */
internal class IdleTimerOwners(private val read: () -> Boolean, private val write: (Boolean) -> Unit) {
    private val owners = mutableSetOf<String>()
    private var previous = false

    fun update(scene: String, awake: Boolean) {
        if (awake) {
            if (owners.add(scene) && owners.size == 1) {
                previous = read()
                write(true)
            }
        } else if (owners.remove(scene) && owners.isEmpty()) write(previous)
    }
}

private val idleTimer = IdleTimerOwners(
    { UIApplication.sharedApplication.idleTimerDisabled },
    { UIApplication.sharedApplication.idleTimerDisabled = it },
)

@Composable
internal fun KeepScreenAwake(window: WindowWorkspace, controller: UIViewController) {
    if (!AppPreferences.keepAwake || !window.hasDocument) return
    DisposableEffect(window, controller) {
        val center = NSNotificationCenter.defaultCenter
        val scene = window.scene
        val queue = NSOperationQueue.mainQueue
        val active = center.addObserverForName(UISceneDidActivateNotification, null, queue) {
            if (it?.`object` == controller.view.window?.windowScene) idleTimer.update(scene, true)
        }
        val inactive = center.addObserverForName(UISceneWillDeactivateNotification, null, queue) {
            if (it?.`object` == controller.view.window?.windowScene) idleTimer.update(scene, false)
        }
        idleTimer.update(scene, controller.view.window?.windowScene?.activationState == UISceneActivationStateForegroundActive)
        onDispose {
            center.removeObserver(active)
            center.removeObserver(inactive)
            idleTimer.update(scene, false)
        }
    }
}
