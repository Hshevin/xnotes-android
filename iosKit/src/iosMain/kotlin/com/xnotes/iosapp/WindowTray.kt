package com.xnotes.iosapp

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.tray.Countdown
import com.xnotes.core.tray.Phase
import com.xnotes.core.tray.Pomodoro
import com.xnotes.core.tray.Run
import com.xnotes.core.tray.Span
import com.xnotes.core.tray.Stopwatch
import com.xnotes.core.tray.TrayItem
import com.xnotes.core.tray.MINUTE_MS
import com.xnotes.iosapp.home.nowMillis
import platform.Foundation.NSUserDefaults

/** The tray at the right of the top bar: what it holds and where its timers are, one set for the window. */
@Stable
internal class WindowTray(
    scene: String,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    private val clock: () -> Long = ::nowMillis,
) {
    private val key = "scene.$scene.tray"

    var items by mutableStateOf<List<TrayItem>>(emptyList())
        private set

    var timer by mutableStateOf(Countdown())
        private set

    var pomodoro by mutableStateOf(Pomodoro())
        private set

    var stopwatch by mutableStateOf(Stopwatch())
        private set

    /** The toolbar is put away; the bar keeps the way back. */
    var toolbarHidden by mutableStateOf(false)
        private set

    var showBattery by mutableStateOf(true)
        private set

    /** The Preferences sheet is open over the note. */
    var preferencesOpen by mutableStateOf(false)
    var adding by mutableStateOf(false)

    /** The wall clock as the tray last read it, so its cells move on as it does. */
    var now by mutableLongStateOf(clock())
        private set

    var clockRevision by mutableLongStateOf(0)
        private set

    fun resume() {
        clockRevision++
        tick()
    }

    val displayTimerMinutes get() = (timer.span.lengthMs / MINUTE_MS).toInt()

    fun nextTickDelay(): Long? {
        val period = when {
            busy -> 500L
            has(TrayItem.CLOCK) -> MINUTE_MS
            else -> return null
        }
        return period - now.mod(period)
    }

    init {
        restore()
    }

    fun has(item: TrayItem): Boolean = item in items

    /** Ticked or unticked in the + menu; an item taken away stops whatever it was doing. */
    fun toggle(item: TrayItem) {
        val leaving = item in items
        items = TrayItem.toggle(items, item)
        if (!leaving) return persist()
        when (item) {
            TrayItem.TIMER -> timer = timer.reset()
            TrayItem.POMODORO -> pomodoro = pomodoro.reset()
            TrayItem.STOPWATCH -> stopwatch = stopwatch.reset()
            TrayItem.HIDE_TOOLBAR -> toolbarHidden = false
            TrayItem.PREFERENCES -> preferencesOpen = false
            TrayItem.CLOCK -> Unit
        }
        persist()
    }

    /** Reads the clock, and lets a timer that has run out say so. */
    fun tick(at: Long = clock()) {
        now = at
        timer = timer.settle(at)
        pomodoro = pomodoro.settle(at)
    }

    /** Something on show moves each second, rather than each minute. */
    val busy: Boolean
        get() = (has(TrayItem.TIMER) && (timer.run == Run.RUNNING || timer.span.blinking(now))) ||
            (has(TrayItem.POMODORO) && (pomodoro.run == Run.RUNNING || pomodoro.span.blinking(now))) ||
            (has(TrayItem.STOPWATCH) && stopwatch.run == Run.RUNNING)

    private inline fun act(change: (Long) -> Unit) {
        val at = clock()
        tick(at)
        change(at)
        persist()
    }

    fun setTimer(ms: Long) = act { timer = timer.withSet(ms) }
    fun startTimer() = act { timer = timer.start(it) }
    fun toggleTimer() = act { timer = timer.toggle(it) }
    fun addMinute() = act { timer = timer.addMinute() }
    fun resetTimer() = act { timer = timer.reset() }

    fun togglePomodoro() = act { pomodoro = pomodoro.toggle(it) }
    fun skipPomodoro() = act { pomodoro = pomodoro.next(it) }
    fun resetPomodoro() = act { pomodoro = pomodoro.reset() }
    fun acknowledgePomodoro() = act { pomodoro = pomodoro.acknowledge(it) }
    fun setPomodoro(focus: Int = pomodoro.focusMin, brk: Int = pomodoro.breakMin, long: Int = pomodoro.longMin) =
        act { pomodoro = pomodoro.withLengths(focus, brk, long) }

    fun toggleStopwatch() = act { stopwatch = stopwatch.toggle(it) }
    fun resetStopwatch() = act { stopwatch = stopwatch.reset() }

    fun toggleToolbar() {
        if (!has(TrayItem.HIDE_TOOLBAR)) return
        toolbarHidden = !toolbarHidden
        persist()
    }

    fun toggleBattery() {
        showBattery = !showBattery
        persist()
    }

    /** Only actions write state. A running interval restores from its absolute end, without polling in the background. */
    private fun persist() {
        val fields = buildMap<String, String> {
            fun span(prefix: String, value: Span) {
                put("$prefix.run", value.run.name)
                put("$prefix.length", value.lengthMs.toString())
                put("$prefix.end", value.endsAt.toString())
                put("$prefix.left", value.leftMs.toString())
                put("$prefix.done", value.doneAt.toString())
            }
            put("items", items.joinToString(",") { it.id })
            put("toolbarHidden", toolbarHidden.toString())
            put("battery", showBattery.toString())
            put("duration", timer.setMs.toString())
            span("timer", timer.span)
            put("focus", pomodoro.focusMin.toString())
            put("break", pomodoro.breakMin.toString())
            put("long", pomodoro.longMin.toString())
            put("phase", pomodoro.phase.name)
            put("round", pomodoro.round.toString())
            span("pomodoro", pomodoro.span)
            put("watch.run", stopwatch.run.name)
            put("watch.start", stopwatch.startedAt.toString())
            put("watch.acc", stopwatch.accMs.toString())
        }
        defaults.setObject(fields, key)
    }

    private fun restore() {
        val values = defaults.dictionaryForKey(key) ?: return
        fun field(key: String) = values[key] as? String
        fun int(key: String, default: Int) = field(key)?.toIntOrNull() ?: default
        fun long(key: String, default: Long = 0L) = field(key)?.toLongOrNull() ?: default
        fun run(prefix: String) = Run.entries.firstOrNull { it.name == field("$prefix.run") } ?: Run.IDLE
        fun span(prefix: String, fallback: Long): Span {
            val length = long("$prefix.length", fallback).takeIf { it > 0 } ?: fallback
            return Span(length, run(prefix), long("$prefix.end"), long("$prefix.left", length).coerceAtLeast(0), long("$prefix.done"))
        }
        items = field("items").orEmpty().split(',').mapNotNull(TrayItem::of).distinct()
        toolbarHidden = has(TrayItem.HIDE_TOOLBAR) && field("toolbarHidden") == "true"
        showBattery = field("battery") != "false"
        val duration = long("duration", Countdown.DEFAULT_MS).coerceIn(Countdown.MIN_MS, Countdown.MAX_MS)
        timer = Countdown(duration, if (has(TrayItem.TIMER)) span("timer", duration) else Span(duration))
        val base = Pomodoro().withLengths(int("focus", 25), int("break", 5), int("long", 15))
        pomodoro = base
        if (has(TrayItem.POMODORO)) {
            val phase = Phase.entries.firstOrNull { it.name == field("phase") } ?: Phase.FOCUS
            pomodoro = base.copy(phase = phase, round = int("round", 1).coerceIn(1, Pomodoro.ROUNDS),
                span = span("pomodoro", base.minutes(phase) * MINUTE_MS))
        }
        if (has(TrayItem.STOPWATCH) && run("watch") != Run.DONE) {
            stopwatch = Stopwatch(run("watch"), long("watch.start"), long("watch.acc").coerceAtLeast(0))
        }
        tick()
    }
}
