package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xnotes.core.tray.*
import com.xnotes.iosapp.home.*
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlinx.coroutines.delay
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.UIKit.UIDevice
import kotlin.math.roundToInt

private val TrayItem.title get() = text(if (this == TrayItem.PREFERENCES) "preferences" else "tray_$id")
private val TrayItem.icon get() = when (this) {
    TrayItem.TIMER -> XnotesIcons.hourglass
    TrayItem.POMODORO -> XnotesIcons.pomodoro
    TrayItem.STOPWATCH -> XnotesIcons.stopwatch
    TrayItem.CLOCK -> XnotesIcons.clock
    TrayItem.HIDE_TOOLBAR -> XnotesIcons.toolbarHide
    TrayItem.PREFERENCES -> XnotesIcons.sliders
}

private val Phase.label get() = text("tray_${name.lowercase()}")
private val Run.action get() = text(when (this) {
    Run.IDLE -> "tray_start"
    Run.RUNNING -> "tray_pause"
    Run.PAUSED -> "tray_resume"
    Run.DONE -> "tray_skip"
})

/** iPadOS battery monitoring belongs to the process, so overlapping scenes share it. */
private object BatteryReadings {
    private var observers = 0
    private var original = false
    fun acquire() {
        if (++observers == 1) {
            original = UIDevice.currentDevice.batteryMonitoringEnabled
            UIDevice.currentDevice.batteryMonitoringEnabled = true
        }
    }
    fun release() {
        if (--observers == 0) UIDevice.currentDevice.batteryMonitoringEnabled = original
    }
}

@Composable
internal fun TrayControls(window: WindowWorkspace, palette: ToolbarPalette, maxWidth: Dp) {
    val tray = window.tray
    var menu by remember { mutableStateOf<TrayItem?>(null) }
    var adding by remember { mutableStateOf(false) }
    val showBattery = tray.has(TrayItem.CLOCK) && tray.showBattery
    if (showBattery) DisposableEffect(Unit) { BatteryReadings.acquire(); onDispose { BatteryReadings.release() } }
    val clock = remember { NSDateFormatter().apply { setLocalizedDateFormatFromTemplate("jm") } }
    LaunchedEffect(tray, tray.items, tray.busy, menu, showBattery) {
        do {
            tray.tick()
            delay(when {
                menu == TrayItem.STOPWATCH && tray.stopwatch.run == Run.RUNNING -> 100L
                tray.busy -> 500L
                else -> MINUTE_MS - tray.now % MINUTE_MS
            })
        } while (tray.busy || tray.has(TrayItem.CLOCK))
    }
    if (tray.items.isNotEmpty()) Row(
        Modifier.widthIn(max = maxWidth).horizontalScroll(rememberScrollState()).fillMaxHeight(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (item in tray.items) key(item) {
            val span = when (item) {
                TrayItem.TIMER -> tray.timer.span
                TrayItem.POMODORO -> tray.pomodoro.span
                else -> null
            }
            val now = tray.now
            val lit = when {
                item == TrayItem.HIDE_TOOLBAR -> tray.toolbarHidden
                span?.run == Run.DONE -> !span.blinking(now) || now / 500 % 2 == 0L
                else -> menu == item
            }
            val tint = if (lit) palette.selectionForeground else palette.text
            val level = if (showBattery) UIDevice.currentDevice.batteryLevel else -1f
            val display = when {
                item == TrayItem.CLOCK -> clock.stringFromDate(NSDate()) +
                    if (level >= 0) "  ${(level * 100).roundToInt()}%" else ""
                item == TrayItem.STOPWATCH && tray.stopwatch.run != Run.IDLE -> TrayTime.elapsed(tray.stopwatch.elapsed(now))
                span != null && span.run != Run.IDLE -> TrayTime.countdown(span.left(now))
                else -> null
            }
            val description = when {
                item == TrayItem.HIDE_TOOLBAR && lit -> text("tray_show_toolbar")
                span?.run == Run.DONE -> fmt("tray_went_off", item.title)
                display != null -> fmt("tray_cell", item.title, display)
                else -> item.title
            }
            Box {
                Row(Modifier.defaultMinSize(minWidth = MinTouchTarget).fillMaxHeight()
                    .clip(RoundedCornerShape(Space.s8))
                    .background(if (lit) palette.selectionBackground else palette.fill)
                    .semantics { contentDescription = description; selected = lit }
                    .clickable(role = Role.Button) {
                        tray.tick()
                        when {
                            item == TrayItem.PREFERENCES -> tray.preferencesOpen = true
                            item == TrayItem.HIDE_TOOLBAR -> tray.toggleToolbar()
                            item == TrayItem.TIMER && tray.timer.run == Run.DONE -> tray.resetTimer()
                            item == TrayItem.POMODORO && tray.pomodoro.run == Run.DONE -> tray.acknowledgePomodoro()
                            else -> menu = item
                        }
                    }.padding(horizontal = Space.s8),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
                ) {
                    if (item != TrayItem.CLOCK) Icon(item.icon, tint, ToolbarSize.icon)
                    if (display != null) Label(display, tint, TextSize.bodyLarge, Modifier.padding(start = Space.s4), FontWeight.Medium)
                }
                if (menu == item) HomeMenu({ menu = null }, width = HomeSize.dialogWidth) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = Space.s16, vertical = Space.s8),
                        verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                        when (item) {
                            TrayItem.TIMER -> TimerPanel(tray)
                            TrayItem.POMODORO -> PomodoroPanel(tray)
                            TrayItem.STOPWATCH -> StopwatchPanel(tray)
                            TrayItem.CLOCK -> MenuRow(text("tray_show_battery"), chosen = tray.showBattery, onClick = tray::toggleBattery)
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
    Box {
        PanelIconAction(text("tray_add"), XnotesIcons.plus, !window.busy, palette) { adding = true }
        if (adding) HomeMenu({ adding = false }) {
            MenuRow(text("open_another"), XnotesIcons.folder) { adding = false; window.homeAll() }
            for (item in TrayItem.entries) MenuRow(item.title, item.icon, tray.has(item)) {
                tray.toggle(item)
            }
        }
    }
}

@Composable
private fun DurationRow(title: String, minutes: Int, range: IntRange, change: (Int) -> Unit) {
    val p = LocalHome.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Label(title, p.text, TextSize.bodyLarge, Modifier.weight(1f), lines = 2)
        HomeIconButton(XnotesIcons.minus, fmt("tray_shorter", title), enabled = minutes > range.first) { change(minutes - 1) }
        Label(fmt("tray_minutes", minutes), p.text, TextSize.bodyLarge)
        HomeIconButton(XnotesIcons.plus, fmt("tray_longer", title), enabled = minutes < range.last) { change(minutes + 1) }
    }
}

@Composable
private fun TimeLabel(title: String, value: String) {
    val p = LocalHome.current
    Label(title, p.textDim, TextSize.bodyLarge)
    Label(value, p.text, TextSize.heading, weight = FontWeight.SemiBold)
}

@Composable
private fun TimerPanel(tray: WindowTray) {
    val timer = tray.timer
    val minutes = (timer.setMs / MINUTE_MS).toInt()
    TimeLabel(fmt("tray_timer_caption", minutes), TrayTime.countdown(timer.span.left(tray.now)))
    if (timer.run == Run.IDLE) {
        DurationRow(text("tray_minutes_set"), minutes, 1..180) { tray.setTimer(it * MINUTE_MS) }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
            for (m in Countdown.PRESETS) HomeChip(m.toString(), minutes == m) { tray.setTimer(m * MINUTE_MS) }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        if (timer.run != Run.IDLE) DialogButton(text("reset"), false, true, tray::resetTimer)
        if (timer.run == Run.RUNNING || timer.run == Run.PAUSED) DialogButton(text("tray_add_minute"), false, true, tray::addMinute)
        if (timer.run != Run.DONE) DialogButton(timer.run.action, true, true) {
            if (timer.run == Run.IDLE) tray.startTimer() else tray.toggleTimer()
        }
    }
}

@Composable
private fun PomodoroPanel(tray: WindowTray) {
    val p = tray.pomodoro
    TimeLabel(fmt("tray_round", p.phase.label, p.round, Pomodoro.ROUNDS), TrayTime.countdown(p.span.left(tray.now)))
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        if (p.run != Run.IDLE) DialogButton(text("reset"), false, true, tray::resetPomodoro)
        if (p.run == Run.RUNNING || p.run == Run.PAUSED) DialogButton(text("tray_skip"), false, true, tray::skipPomodoro)
        DialogButton(if (p.run == Run.DONE) p.next(tray.now).phase.label else p.run.action, true, true, tray::togglePomodoro)
    }
    DurationRow(Phase.FOCUS.label, p.focusMin, 5..90) { tray.setPomodoro(focus = it) }
    DurationRow(Phase.BREAK.label, p.breakMin, 1..30) { tray.setPomodoro(brk = it) }
    DurationRow(Phase.LONG_BREAK.label, p.longMin, 5..60) { tray.setPomodoro(long = it) }
}

@Composable
private fun StopwatchPanel(tray: WindowTray) {
    val watch = tray.stopwatch
    TimeLabel(text("tray_stopwatch"), TrayTime.elapsed(watch.elapsed(tray.now), tenths = true))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        DialogButton(text("reset"), false, watch.run != Run.IDLE, tray::resetStopwatch)
        DialogButton(watch.run.action, true, true, tray::toggleStopwatch)
    }
}

@Composable
internal fun TrayPreferences(window: WindowWorkspace) {
    val tray = window.tray
    if (!tray.preferencesOpen) return
    val state = window.focused.home
    val scope = rememberCoroutineScope()
    val actions = remember(state) { HomeActions(state, scope) }
    val sheet = remember(state) { mutableStateOf<HomeSheet?>(null) }
    LaunchedEffect(actions) { actions.reload() }
    val p = LocalHome.current
    CompositionLocalProvider(LocalHomeState provides state, LocalActions provides actions, LocalSheet provides sheet) {
        Dialog({ tray.preferencesOpen = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val shape = RoundedCornerShape(HomeSize.sheetCorner)
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(Space.s24)
                .widthIn(max = HomeSize.dialogWidth * 2).fillMaxWidth().fillMaxHeight(0.9f)
                .clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = Space.s16), verticalAlignment = Alignment.CenterVertically) {
                    Label(text("preferences"), p.text, TextSize.heading, Modifier.weight(1f), FontWeight.Medium)
                    HomeIconButton(XnotesIcons.close, text("tray_close_preferences")) { tray.preferencesOpen = false }
                }
                PreferencesPane(state)
            }
            HomeSheets(state)
        }
    }
}
