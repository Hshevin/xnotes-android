package com.xnotes.iosapp

import com.xnotes.core.tray.*
import com.xnotes.kio.Uuids
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class WindowTrayTest {
    private val suite = Uuids.random()
    private val defaults = NSUserDefaults(suiteName = suite)
    private var now = 1_800_000_000_000L
    private fun tray(scene: String = "A") = WindowTray(scene, defaults) { now }

    @AfterTest fun clean() = defaults.removePersistentDomainForName(suite)

    @Test fun runningTimerCatchesUpAcrossRestartWithoutTouchingAnotherWindow() {
        val a = tray()
        a.toggle(TrayItem.TIMER)
        a.setTimer(MINUTE_MS)
        a.startTimer()
        a.addMinute()
        now += 75_000
        val resumed = tray()
        assertEquals(45_000L, resumed.timer.span.left(now))
        resumed.toggleTimer()
        now += 300_000
        assertEquals(Run.PAUSED, tray().timer.run)
        assertEquals(45_000L, tray().timer.span.left(now))
        tray().toggleTimer()
        now += 46_000
        val done = tray()
        assertEquals(Run.DONE, done.timer.run)
        assertTrue(done.timer.span.blinking(now))
        assertTrue(tray("B").items.isEmpty())
        done.resetTimer()
        assertEquals(1L, tray().timer.span.lengthMs / MINUTE_MS)
    }

    @Test fun stopwatchKeepsPausedTimeAndRemovingControlsStopsTheirActivities() {
        val a = tray()
        a.toggle(TrayItem.STOPWATCH)
        a.toggleStopwatch()
        now += 4_789
        assertEquals("0:04.7", TrayTime.elapsed(tray().stopwatch.elapsed(now), tenths = true))
        tray().toggleStopwatch()
        now += 2_200
        assertEquals(4_789L, tray().stopwatch.elapsed(now))
        tray().toggleStopwatch()
        now += 1_000
        assertEquals(5_789L, tray().stopwatch.elapsed(now))
        val b = tray()
        b.toggle(TrayItem.STOPWATCH)
        b.toggle(TrayItem.STOPWATCH)
        assertEquals(Run.IDLE, tray().stopwatch.run)
        b.toggle(TrayItem.HIDE_TOOLBAR)
        b.toggleToolbar()
        b.toggle(TrayItem.CLOCK)
        b.toggleBattery()
        b.toggle(TrayItem.PREFERENCES)
        b.preferencesOpen = true
        assertTrue(tray().toolbarHidden)
        assertFalse(tray().showBattery)
        assertFalse(tray().preferencesOpen)
        b.toggle(TrayItem.HIDE_TOOLBAR)
        assertFalse(tray().toolbarHidden)
        assertEquals(listOf(TrayItem.PREFERENCES, TrayItem.CLOCK, TrayItem.STOPWATCH), tray().items)
    }

    @Test fun pomodoroRetainsItsPhaseAndUsesNewDurationsStartingNextPeriod() {
        val a = tray()
        a.toggle(TrayItem.POMODORO)
        a.setPomodoro(5, 2, 10)
        a.togglePomodoro()
        a.setPomodoro(7, 3, 15)
        now += 5 * MINUTE_MS
        val done = tray()
        assertEquals(Run.DONE, done.pomodoro.run)
        done.acknowledgePomodoro()
        assertEquals(Phase.BREAK, tray().pomodoro.phase)
        assertEquals(3 * MINUTE_MS, tray().pomodoro.span.left(now))
        tray().skipPomodoro()
        assertEquals(2, tray().pomodoro.round)
        assertEquals(7 * MINUTE_MS, tray().pomodoro.span.left(now))
    }
    @Test fun hiddenControlsKeepTheirConfigurationButDoNotStartOrHideTools() {
        val a = tray()
        a.toggleToolbar()
        assertFalse(a.toolbarHidden)
        a.toggle(TrayItem.TIMER)
        a.setTimer(45 * MINUTE_MS)
        a.startTimer()
        a.addMinute()
        assertEquals(46, a.displayTimerMinutes)
        a.toggle(TrayItem.TIMER)
        a.toggle(TrayItem.POMODORO)
        a.setPomodoro(50, 10, 20)
        a.togglePomodoro()
        a.toggle(TrayItem.POMODORO)
        val reloaded = tray()
        assertNull(reloaded.nextTickDelay())
        reloaded.toggle(TrayItem.TIMER)
        reloaded.toggle(TrayItem.POMODORO)
        assertEquals(45, reloaded.displayTimerMinutes)
        assertEquals(Run.IDLE, reloaded.timer.run)
        assertEquals(Pomodoro().withLengths(50, 10, 20), reloaded.pomodoro)
        reloaded.toggle(TrayItem.CLOCK)
        now += 123_400L
        reloaded.resume()
        assertEquals(56_600L, reloaded.nextTickDelay())
        reloaded.startTimer()
        assertEquals(100L, reloaded.nextTickDelay())
    }
}
