package com.anmol.daymark

import android.content.Context
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val Late get() = Danger
private const val MAX_IMPORTANT = 5
private const val TODAY_BLOCKS_FOLDER = "today-blocks"
private const val SEC_OVERDUE = "sec-overdue"
private const val SEC_TODAY = "sec-today"
private const val SEC_HABITS = "sec-habits"
private const val SEC_IMPORTANT = "sec-important"
private val REORDERABLE_SECTIONS = setOf("overdue", "today", "habits", "important")
private val BlockCardShape = RoundedCornerShape(22.dp)
private val SectionLabelShape = RoundedCornerShape(14.dp)
private val RowShape = RoundedCornerShape(14.dp)
private val DragGhostShape = RoundedCornerShape(20.dp)

/** Persists the user's top-level block order on Today across app launches. */
internal object TodayLayoutOrder {
    private const val PREFS = "daymark_settings"
    private const val KEY = "today_block_order"

    var version by mutableStateOf(0)
        private set

    fun sortKeys(context: Context, available: List<String>): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return available
        val saved = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) { for (i in 0 until arr.length()) add(arr.getString(i)) }
        }.getOrNull() ?: return available
        val present = available.toSet()
        val seen = HashSet<String>(available.size)
        val ordered = ArrayList<String>(available.size)
        for (key in saved) {
            if (key in present && seen.add(key)) ordered.add(key)
        }
        for (key in available) {
            if (seen.add(key)) ordered.add(key)
        }
        return ordered
    }

    fun save(context: Context, keys: List<String>) {
        val arr = JSONArray()
        keys.forEach { arr.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
        version++
    }
}

/** Everything the Today screen shows, already sorted; each list is empty when its section should be hidden. */
internal data class TodayAgenda(
    val overdue: List<BoardCard>,
    /** Timed events and tasks in time order, open ones first only within the same minute (done tasks stay in place, struck through). */
    val timed: List<DayEntry>,
    /** Untimed tasks (open first) and all-day events. */
    val untimed: List<DayEntry>,
    /** Habits not checked in yet, then the done ones. */
    val habits: List<DayEntry>,
    val running: List<BoardCard>,
    val important: List<BoardCard>,
    /** The timed entry happening now, or else the next one still to come. */
    val focusId: String?,
    val tasksLeft: Int,
    val eventsLeft: Int,
    val habitsLeft: Int,
    /** Everything dated tomorrow (no habits), timed in time order then untimed. */
    val tomorrow: List<DayEntry> = emptyList(),
    /** The days after tomorrow up to the end of the week (or the next 7 days), each with its entries; empty days are left out. */
    val week: List<Pair<Long, List<DayEntry>>> = emptyList(),
    val weekLabel: String = "THIS WEEK"
) {
    /** Something to show after today's sections. */
    val hasUpcoming get() = tomorrow.isNotEmpty() || week.isNotEmpty()
    /** Nothing is waiting on you (a suggested next to-do with no date or priority doesn't count). */
    val clear get() = overdue.isEmpty() && tasksLeft == 0 && eventsLeft == 0 && habitsLeft == 0 && running.isEmpty() && important.isEmpty()
    /** Nothing at all to show, not even finished items. */
    val empty get() = clear && timed.isEmpty() && untimed.isEmpty() && habits.isEmpty()
}

/** Timed entries in time order, then untimed ones (open before done). Habits are left out: they are daily and would only repeat. */
private fun upcomingOn(cards: List<BoardCard>, day: Long): List<DayEntry> {
    val dated = entriesFor(cards, day).filter { it.card.kind != CardKind.HABIT }
    return dated.filter { it.minute != null }.sortedWith(compareBy<DayEntry> { it.minute }.thenBy { it.card.createdAt }) +
        dated.filter { it.minute == null }.sortedWith(compareBy<DayEntry> { it.done }.thenBy { it.card.createdAt })
}

/**
 * Days shown under "This week": after tomorrow up to the last day of the week, using the Calendar strip's convention
 * (weeks run Sunday to Saturday). When today or tomorrow is already that last day there is nothing left of the week,
 * so it becomes the 7 days after tomorrow instead ("Next 7 days").
 */
internal fun weekDays(today: Long): Pair<List<Long>, String> {
    val lastOfWeek = today + (6 - LocalDate.ofEpochDay(today).dayOfWeek.value % 7)
    return if (lastOfWeek <= today + 1) (today + 2..today + 8).toList() to "NEXT 7 DAYS" else (today + 2..lastOfWeek).toList() to "THIS WEEK"
}

private fun DayEntry.endMinute() = (minute ?: 0) + maxOf(card.durationMinutes, 1)

internal fun todayAgenda(snapshot: BoardSnapshot, today: Long, nowMinute: Int): TodayAgenda {
    val cards = snapshot.cards
    val overdue = cards.filter { it.kind == CardKind.TASK && !it.completed && it.dueDay != null && it.dueDay < today }
        .sortedWith(compareBy<BoardCard> { it.listOrder == null }.thenBy { it.listOrder ?: 0 }.thenBy { it.dueDay }.thenBy { it.dueMinute ?: -1 }.thenBy { it.createdAt })
    val entries = entriesFor(cards, today)
    val dated = entries.filter { it.card.kind != CardKind.HABIT }
    val timed = dated.filter { it.minute != null }.sortedWith(compareBy<DayEntry> { it.minute }.thenBy { it.card.createdAt })
    val untimed = dated.filter { it.minute == null }.sortedWith(compareBy<DayEntry> { it.done }.thenBy { it.card.createdAt })
    val habits = entries.filter { it.card.kind == CardKind.HABIT }
        .sortedWith(compareBy<DayEntry> { it.done }.thenBy { it.card.listOrder == null }.thenBy { it.card.listOrder ?: 0 }.thenBy { it.card.createdAt })
    val focus = timed.firstOrNull { !it.done && it.endMinute() > nowMinute }
    val openToday = dated.filter { it.card.kind == CardKind.TASK && !it.done }.size
    val eventsLeft = timed.count { it.card.kind == CardKind.EVENT && it.endMinute() > nowMinute } + untimed.count { it.card.kind == CardKind.EVENT }
    val (days, weekLabel) = weekDays(today)
    return TodayAgenda(
        overdue = overdue,
        timed = timed,
        untimed = untimed,
        habits = habits,
        running = cards.filter { it.kind == CardKind.TIMER && it.activeSinceMillis != null },
        important = cards.filter { it.kind == CardKind.TASK && !it.completed && it.important && it.dueDay == null }
            .sortedWith(compareBy<BoardCard> { it.listOrder == null }.thenBy { it.listOrder ?: 0 }.thenBy { it.createdAt })
            .take(MAX_IMPORTANT),
        focusId = focus?.card?.id,
        tasksLeft = overdue.size + openToday,
        eventsLeft = eventsLeft,
        habitsLeft = habits.count { !it.done },
        tomorrow = upcomingOn(cards, today + 1),
        week = days.map { it to upcomingOn(cards, it) }.filter { it.second.isNotEmpty() },
        weekLabel = weekLabel
    )
}

private fun TodayAgenda.summary(): String {
    fun part(n: Int, one: String, many: String = one + "s") = if (n > 0) "$n ${if (n == 1) one else many}" else null
    val parts = listOfNotNull(part(tasksLeft, "task"), part(eventsLeft, "event"), part(habitsLeft, "habit"))
    return if (parts.isEmpty()) "Nothing left today" else parts.joinToString(" · ") + " left"
}

private fun lateLabel(dueDay: Long, today: Long): String {
    val days = today - dueDay
    return if (days <= 1) "Yesterday" else "$days days ago"
}

private fun formatElapsed(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun metaFor(card: BoardCard, extra: String? = null): String = listOfNotNull(
    extra,
    if (card.repeat.isNotBlank()) Repeat.fromId(card.repeat).label else null
).joinToString(" · ")

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TodayScreen(
    snapshot: BoardSnapshot,
    timerTick: Long,
    clockKey: Int,
    onEdit: (BoardCard) -> Unit,
    onComplete: (BoardCard) -> Unit,
    onReopen: (BoardCard) -> Unit,
    onReschedule: (BoardCard) -> Unit,
    onHabitCheckIn: (BoardCard) -> Unit,
    onToggleTimer: (BoardCard) -> Unit,
    onDelete: (BoardCard) -> Unit,
    onPlaceCards: (List<String>) -> Unit = {}
) {
    // Same idea as the Calendar screen's clock: tick on the minute so "now", overdue and the date follow real time (also past midnight and on resume).
    var tick by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(clockKey) {
        tick = System.currentTimeMillis()
        while (true) {
            delay(60_000 - System.currentTimeMillis() % 60_000 + 50)
            tick = System.currentTimeMillis()
        }
    }
    val now = remember(tick) { LocalDateTime.now() }
    val today = now.toLocalDate().toEpochDay()
    val nowMinute = now.hour * 60 + now.minute
    val agenda = remember(snapshot.cards, today, nowMinute) { todayAgenda(snapshot, today, nowMinute) }
    val todayEntries = remember(agenda) {
        (agenda.timed + agenda.untimed).let { all ->
            if (all.any { it.card.listOrder != null }) {
                all.sortedWith(compareBy<DayEntry> { it.done }.thenBy { it.card.listOrder == null }.thenBy { it.card.listOrder ?: 0 })
            } else all
        }
    }
    val context = LocalContext.current
    val widgetController = rememberTodayWidgetsController(snapshot, agenda, today, nowMinute)
    val widgetVersion = TodayWidgetStore.version
    val widgets = remember(widgetVersion) { TodayWidgetStore.listOnToday(context) }
    val widgetMap = remember(widgets) { widgets.associateBy { "widget:${it.id}" } }

    Ai.load(context)
    val showBrief = Ai.enabled && Ai.brief != BriefMode.OFF
    val layoutOrderVersion = TodayLayoutOrder.version
    val naturalKeys = remember(showBrief, widgets, agenda, todayEntries) {
        buildList {
            if (showBrief) add("brief")
            widgets.forEach { add("widget:${it.id}") }
            if (agenda.overdue.isNotEmpty()) add("overdue")
            if (todayEntries.isNotEmpty()) add("today")
            if (agenda.habits.isNotEmpty()) add("habits")
            if (agenda.running.isNotEmpty()) add("running")
            if (agenda.important.isNotEmpty()) add("important")
            if (agenda.tomorrow.isNotEmpty()) add("tomorrow")
            if (agenda.week.isNotEmpty()) add("week")
        }
    }
    val orderedKeys = remember(naturalKeys, layoutOrderVersion) {
        TodayLayoutOrder.sortKeys(context, naturalKeys)
    }

    val haptic = LocalHapticFeedback.current
    val dragScope = rememberCoroutineScope()
    val drag = remember { TaskDragState(dragScope) }
    drag.compactDragHeightPx = with(LocalDensity.current) { 56.dp.toPx() }
    drag.onTargetEnter = { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
    drag.onSlotChange = { haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
    drag.onLand = { haptic.performHapticFeedback(HapticFeedbackType.GestureEnd) }
    drag.onTrash = { card ->
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
        if (card.columnId == TODAY_BLOCKS_FOLDER && card.id.startsWith("widget:")) {
            TodayWidgetStore.setOnToday(context, card.id.removePrefix("widget:"), false)
        } else {
            onDelete(card)
        }
    }
    drag.onPlace = { order, _ ->
        if (drag.homePage == TODAY_BLOCKS_FOLDER) {
            TodayLayoutOrder.save(context, order)
            TodayWidgetStore.reorder(context, order.filter { it.startsWith("widget:") }.map { it.removePrefix("widget:") })
        } else {
            onPlaceCards(order)
        }
    }
    val overdueOrder = remember(agenda.overdue) { agenda.overdue.map { it.id } }
    val todayOrder = remember(todayEntries) { todayEntries.map { it.card.id } }
    val habitsOrder = remember(agenda.habits) { agenda.habits.map { it.card.id } }
    val importantOrder = remember(agenda.important) { agenda.important.map { it.id } }
    SideEffect {
        if (drag.folderOrders[TODAY_BLOCKS_FOLDER] != orderedKeys) drag.folderOrders[TODAY_BLOCKS_FOLDER] = orderedKeys
        if (drag.folderOrders[SEC_OVERDUE] != overdueOrder) drag.folderOrders[SEC_OVERDUE] = overdueOrder
        if (drag.folderOrders[SEC_TODAY] != todayOrder) drag.folderOrders[SEC_TODAY] = todayOrder
        if (drag.folderOrders[SEC_HABITS] != habitsOrder) drag.folderOrders[SEC_HABITS] = habitsOrder
        if (drag.folderOrders[SEC_IMPORTANT] != importantOrder) drag.folderOrders[SEC_IMPORTANT] = importantOrder
    }
    LaunchedEffect(drag.card?.id) {
        drag.allowTrash = when {
            drag.card == null -> true
            drag.homePage == TODAY_BLOCKS_FOLDER -> drag.card?.id?.startsWith("widget:") == true
            else -> true
        }
    }
    DragEffects(drag)
    val draggingBlock = drag.card != null && drag.homePage == TODAY_BLOCKS_FOLDER
    val draggingSection = drag.homePage.takeIf { drag.card != null && it != TODAY_BLOCKS_FOLDER }

    @Composable
    fun renderSection(key: String, reportRows: Boolean, labelModifier: Modifier = Modifier) {
        when (key) {
            "overdue" -> TodaySection("OVERDUE", agenda.overdue.size.toString(), Late, labelModifier) {
                val firstId = overdueOrder.firstOrNull()
                agenda.overdue.forEachIndexed { i, card ->
                    DraggableRowWrap(drag, SEC_OVERDUE, card.id, i, firstId, reportRows) {
                        TodayRow(
                            title = card.title,
                            meta = metaFor(card, listOfNotNull(lateLabel(card.dueDay!!, today), card.dueMinute?.let { formatClock(it).replace(" ", "") }).joinToString(" · ")),
                            metaColor = Late,
                            shrunk = draggingSection == SEC_OVERDUE,
                            onClick = { onEdit(card) },
                            leading = { TaskCheck(card, onComplete, onReopen) },
                            badges = badgesFor(card).filter { it != ZenIcon.Repeat },
                            modifier = Modifier.dragRow(drag, card, SEC_OVERDUE, overdueOrder, RowShape, report = reportRows) { onEdit(card) },
                            trailing = { Pill("Today", ZenIcon.ArrowRight) { onReschedule(card) } }
                        )
                    }
                }
                if (reportRows && drag.card != null && drag.reorderable && drag.slotPage == SEC_OVERDUE) {
                    DropSlot(drag, drag.siblings.size, startOpen = !drag.switched && drag.originSlot == drag.siblings.size)
                }
            }
            "today" -> {
                val hasTimes = agenda.timed.isNotEmpty()
                val open = todayEntries.count { !it.done }
                val firstId = todayOrder.firstOrNull()
                TodaySection("TODAY", if (open > 0) open.toString() else null, TodoMuted, labelModifier) {
                    todayEntries.forEachIndexed { i, entry ->
                        val card = entry.card
                        val isEvent = card.kind == CardKind.EVENT
                        val focused = card.id == agenda.focusId
                        val past = entry.minute != null && !entry.done && entry.endMinute() <= nowMinute && isEvent
                        DraggableRowWrap(drag, SEC_TODAY, card.id, i, firstId, reportRows) {
                            TodayRow(
                                title = card.title,
                                meta = metaFor(card, if (card.durationMinutes > 0 && entry.minute != null) "until ${formatClock((entry.minute + card.durationMinutes) % (24 * 60)).replace(" ", "")}" else if (isEvent && entry.minute == null) "All day" else null),
                                timeLabel = if (!hasTimes) null else entry.minute?.let { formatClock(it).replace(" ", "") } ?: "Anytime",
                                badge = if (focused) (if ((entry.minute ?: 0) <= nowMinute) "NOW" else "NEXT") else null,
                                highlight = focused,
                                done = entry.done,
                                dim = past,
                                shrunk = draggingSection == SEC_TODAY,
                                badges = badgesFor(card).filter { it != ZenIcon.Repeat },
                                onClick = { onEdit(card) },
                                modifier = Modifier.dragRow(drag, card, SEC_TODAY, todayOrder, RowShape, report = reportRows) { onEdit(card) },
                                leading = { if (isEvent) Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { Glyph(ZenIcon.Calendar, CalendarBlue, 20.dp) } else TaskCheck(card, onComplete, onReopen) }
                            )
                        }
                    }
                    if (reportRows && drag.card != null && drag.reorderable && drag.slotPage == SEC_TODAY) {
                        DropSlot(drag, drag.siblings.size, startOpen = !drag.switched && drag.originSlot == drag.siblings.size)
                    }
                }
            }
            "habits" -> TodaySection("HABITS", agenda.habitsLeft.takeIf { it > 0 }?.toString(), TodoMuted, labelModifier) {
                val firstId = habitsOrder.firstOrNull()
                agenda.habits.forEachIndexed { i, entry ->
                    val card = entry.card
                    val streak = currentStreak(card.checkIns, today)
                    DraggableRowWrap(drag, SEC_HABITS, card.id, i, firstId, reportRows) {
                        TodayRow(
                            title = card.title,
                            meta = listOfNotNull(if (card.habitEvent) "Daily event" else "Daily", card.dueMinute?.let { formatClock(it).replace(" ", "") }).joinToString(" · "),
                            badges = listOfNotNull(reminderIcon(card.remind)),
                            done = entry.done,
                            shrunk = draggingSection == SEC_HABITS,
                            onClick = { onEdit(card) },
                            modifier = Modifier.dragRow(drag, card, SEC_HABITS, habitsOrder, RowShape, report = reportRows) { onEdit(card) },
                            leading = { CheckCircle(entry.done, if (entry.done) "Undo check-in" else "Check in", habitColor(card)) { onHabitCheckIn(card) } },
                            trailing = { if (streak > 0) MetaLine("$streak", habitColor(card), 14.sp, leading = ZenIcon.Flame, weight = FontWeight.SemiBold) }
                        )
                    }
                }
                if (reportRows && drag.card != null && drag.reorderable && drag.slotPage == SEC_HABITS) {
                    DropSlot(drag, drag.siblings.size, startOpen = !drag.switched && drag.originSlot == drag.siblings.size)
                }
            }
            "running" -> TodaySection("RUNNING", null, TodoMuted, labelModifier) {
                agenda.running.forEachIndexed { i, card ->
                    if (i > 0) RowDivider()
                    val session = maxOf(timerTick, card.activeSinceMillis ?: 0L) - (card.activeSinceMillis ?: 0L)
                    TodayRow(
                        title = card.title, meta = formatElapsed(session), metaColor = Amber,
                        onClick = { onEdit(card) }, onDelete = { onDelete(card) },
                        leading = { Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { Glyph(ZenIcon.Clock, Amber, 22.dp) } },
                        trailing = { Pill("Stop", ZenIcon.Stop) { onToggleTimer(card) } }
                    )
                }
            }
            "important" -> TodaySection("IMPORTANT, NO DATE", null, TodoMuted, labelModifier) {
                val firstId = importantOrder.firstOrNull()
                agenda.important.forEachIndexed { i, card ->
                    DraggableRowWrap(drag, SEC_IMPORTANT, card.id, i, firstId, reportRows) {
                        TodayRow(
                            title = card.title,
                            meta = metaFor(card),
                            shrunk = draggingSection == SEC_IMPORTANT,
                            onClick = { onEdit(card) },
                            modifier = Modifier.dragRow(drag, card, SEC_IMPORTANT, importantOrder, RowShape, report = reportRows) { onEdit(card) },
                            leading = { TaskCheck(card, onComplete, onReopen) },
                            trailing = { Glyph(ZenIcon.StarFilled, Amber, 16.dp) }
                        )
                    }
                }
                if (reportRows && drag.card != null && drag.reorderable && drag.slotPage == SEC_IMPORTANT) {
                    DropSlot(drag, drag.siblings.size, startOpen = !drag.switched && drag.originSlot == drag.siblings.size)
                }
            }
            "tomorrow" -> {
                val hasTimes = agenda.tomorrow.any { it.minute != null }
                TodaySection("TOMORROW", agenda.tomorrow.count { !it.done }.takeIf { it > 0 }?.toString(), TodoMuted, labelModifier) {
                    agenda.tomorrow.forEachIndexed { i, entry ->
                        if (i > 0) RowDivider()
                        UpcomingRow(entry, hasTimes, onEdit, onDelete, onComplete, onReopen)
                    }
                }
            }
            "week" -> TodaySection(agenda.weekLabel, agenda.week.sumOf { (_, list) -> list.count { !it.done } }.takeIf { it > 0 }?.toString(), TodoMuted, labelModifier) {
                agenda.week.forEachIndexed { i, (day, entries) ->
                    if (i > 0) RowDivider()
                    Text(
                        LocalDate.ofEpochDay(day).format(DateTimeFormatter.ofPattern("EEE d", Locale.getDefault())), color = TodoMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 0.dp)
                    )
                    val hasTimes = entries.any { it.minute != null }
                    entries.forEach { entry -> UpcomingRow(entry, hasTimes, onEdit, onDelete, onComplete, onReopen) }
                }
            }
        }
    }

    val header: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(start = 22.dp, end = 16.dp, top = 14.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(todayLabel(), color = TodoMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, modifier = Modifier.weight(1f))
                LayoutToggle(Layouts.TODAY)
                SettingsButton()
            }
            Text(
                "Today", color = TodoText, fontSize = if (Look.light) 44.sp else 34.sp, fontWeight = if (Look.light) FontWeight.Black else FontWeight.Bold,
                letterSpacing = if (Look.light) (-1).sp else 0.sp, modifier = Modifier.padding(top = 6.dp)
            )
            Text(agenda.summary(), color = TodoMuted, fontSize = 15.sp, modifier = Modifier.padding(top = 2.dp))
            val doable = remember(agenda) { (agenda.timed + agenda.untimed + agenda.habits).filter { it.card.kind == CardKind.TASK || it.card.kind == CardKind.HABIT } }
            DayProgress(doable.count { it.done }, doable.size, Modifier.fillMaxWidth().padding(top = 14.dp, end = 6.dp))
        }
    }
    val clearPanel: @Composable () -> Unit = {
        Panel(Modifier.padding(horizontal = 14.dp).padding(bottom = 14.dp)) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(ZenIcon.Check, TodoBlue, 26.dp)
                Column(Modifier.padding(start = 14.dp)) {
                    Text("All clear for today", color = TodoText, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text("Tap + to add something", color = TodoMuted, fontSize = 13.sp)
                }
            }
        }
    }

    fun blockTitle(key: String): String = when {
        key == "brief" -> "Your day"
        key.startsWith("widget:") -> widgetMap[key]?.title?.ifBlank { "Widget" } ?: "Widget"
        key == "overdue" -> "Overdue"
        key == "today" -> "Today"
        key == "habits" -> "Habits"
        key == "running" -> "Running"
        key == "important" -> "Important, no date"
        key == "tomorrow" -> "Tomorrow"
        key == "week" -> agenda.weekLabel.lowercase().replaceFirstChar { it.uppercase() }
        else -> key
    }

    fun blockCountLabel(key: String): String? = when (key) {
        "overdue" -> agenda.overdue.size.toString()
        "today" -> todayEntries.count { !it.done }.takeIf { it > 0 }?.toString()
        "habits" -> agenda.habitsLeft.takeIf { it > 0 }?.toString()
        "running" -> agenda.running.size.toString()
        "important" -> agenda.important.size.toString()
        "tomorrow" -> agenda.tomorrow.count { !it.done }.takeIf { it > 0 }?.toString()
        "week" -> agenda.week.sumOf { (_, list) -> list.count { !it.done } }.takeIf { it > 0 }?.toString()
        else -> null
    }

    val columnParts = orderedKeys.mapNotNull { key ->
        when {
            key == "brief" -> TodayPart("brief", "Your day") { _ ->
                TodayBriefCard(agenda, today, nowMinute)
            }
            key.startsWith("widget:") -> widgetMap[key]?.let { w ->
                TodayPart(key, w.title.ifBlank { "Widget" }) { _ ->
                    TodayWidgetCard(spec = w, storeVersion = widgetVersion, controller = widgetController)
                }
            }
            key in setOf("overdue", "today", "habits", "running", "important", "tomorrow", "week") -> {
                val chip = if (key == "important") "Important" else blockTitle(key)
                TodayPart(key, chip) { shown -> renderSection(key, shown) }
            }
            else -> null
        }
    }
    val nothing = agenda.empty && !agenda.hasUpcoming && widgets.isEmpty()

    Box(Modifier.fillMaxSize()) {
        Crossfade(Layouts.columns(Layouts.TODAY), animationSpec = tween(260), label = "todayLayout") { columns ->
            if (!columns || nothing || columnParts.isEmpty()) {
                val listState = rememberLazyListState()
                LazyColumn(
                    Modifier.fillMaxSize()
                        .dragScrollArea(drag, TODAY_BLOCKS_FOLDER, listState)
                        .dragScrollArea(drag, SEC_OVERDUE, listState)
                        .dragScrollArea(drag, SEC_TODAY, listState)
                        .dragScrollArea(drag, SEC_HABITS, listState)
                        .dragScrollArea(drag, SEC_IMPORTANT, listState),
                    state = listState,
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    item(key = "header") { header() }
                    if (nothing) {
                        if ("brief" in orderedKeys) item(key = "brief") { TodayBriefCard(agenda, today, nowMinute) }
                        item(key = "empty") { AllClear(Modifier.fillParentMaxHeight(.55f)) }
                        return@LazyColumn
                    }
                    if (agenda.clear) item(key = "clear") { clearPanel() }
                    orderedKeys.forEachIndexed { blockIndex, blockKey ->
                        item(key = blockKey) {
                            Column(Modifier.animateItem()) {
                                if (drag.card != null && drag.reorderable && drag.slotPage == TODAY_BLOCKS_FOLDER && blockKey != drag.card?.id) {
                                    val slotIndex = drag.siblings.indexOf(blockKey)
                                    if (slotIndex >= 0) {
                                        DropSlot(drag, slotIndex, startOpen = !drag.switched && slotIndex == drag.originSlot)
                                    }
                                }
                                val sentinel = remember(blockKey, widgetMap[blockKey]?.title, agenda.weekLabel) {
                                    blockSentinel(blockKey, blockTitle(blockKey))
                                }
                                if (draggingBlock && blockKey != drag.card?.id) {
                                    val (icon, tint) = blockGhostStyle(blockKey, widgetMap[blockKey])
                                    CompactTodayBlockRow(
                                        icon = icon,
                                        tint = tint,
                                        title = blockTitle(blockKey),
                                        countLabel = blockCountLabel(blockKey),
                                        modifier = Modifier
                                            .padding(horizontal = 14.dp, vertical = 4.dp)
                                            .dragRow(drag, sentinel, TODAY_BLOCKS_FOLDER, orderedKeys, DragGhostShape) {}
                                    )
                                } else {
                                    // Keep the lifted block's original branch mounted at zero height so its dragRow pointerInput stays alive.
                                    val hideLiftedBlock = draggingBlock && blockKey == drag.card?.id
                                    Box(
                                        if (hideLiftedBlock) Modifier
                                            .layout { m, c -> val p = m.measure(c); layout(p.width, 0) { p.place(0, 0) } }
                                            .graphicsLayer { alpha = 0f }
                                        else Modifier
                                    ) {
                                        when {
                                            blockKey == "brief" -> TodayBriefCard(
                                                agenda, today, nowMinute,
                                                modifier = Modifier.dragRow(drag, sentinel, TODAY_BLOCKS_FOLDER, orderedKeys, BlockCardShape) {}
                                            )
                                            blockKey.startsWith("widget:") -> widgetMap[blockKey]?.let { widget ->
                                                TodayWidgetCard(
                                                    spec = widget,
                                                    storeVersion = widgetVersion,
                                                    controller = widgetController,
                                                    headerModifier = Modifier.dragRow(drag, sentinel, TODAY_BLOCKS_FOLDER, orderedKeys, BlockCardShape) {}
                                                )
                                            }
                                            else -> {
                                                if (blockIndex > 0 && (blockKey == "tomorrow" || blockKey == "week")) DayDivider()
                                                renderSection(
                                                    blockKey,
                                                    reportRows = true,
                                                    labelModifier = Modifier.fillMaxWidth().dragRow(drag, sentinel, TODAY_BLOCKS_FOLDER, orderedKeys, SectionLabelShape) {}
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "slot-end-$TODAY_BLOCKS_FOLDER") {
                        if (drag.card != null && drag.reorderable && drag.slotPage == TODAY_BLOCKS_FOLDER) {
                            DropSlot(drag, drag.siblings.size, startOpen = !drag.switched && drag.originSlot == drag.siblings.size)
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    header()
                    if (agenda.clear) clearPanel()
                    val pager = rememberPagerState(pageCount = { columnParts.size })
                    val scope = rememberCoroutineScope()
                    val chips = rememberLazyListState()
                    LaunchedEffect(pager.currentPage) { runCatching { chips.animateScrollToItem(pager.currentPage) } }
                    LazyRow(
                        state = chips, contentPadding = PaddingValues(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(columnParts.size, key = { columnParts[it].key }) { i ->
                            SectionChip(columnParts[i].chip, selected = pager.currentPage == i) { scope.launch { pager.animateScrollToPage(i, animationSpec = PageSpring) } }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalPager(
                        pager, Modifier.weight(1f).fillMaxWidth(), flingBehavior = rubberFling(pager), key = { columnParts.getOrNull(it)?.key ?: it }
                    ) { i ->
                        val part = columnParts.getOrNull(i) ?: return@HorizontalPager
                        val shown = i == pager.currentPage
                        val colListState = rememberLazyListState()
                        val secKey = "sec-${part.key}"
                        LazyColumn(
                            Modifier.fillMaxSize().bounce(pager, i)
                                .then(if (shown && part.key in REORDERABLE_SECTIONS) Modifier.dragScrollArea(drag, secKey, colListState) else Modifier),
                            state = colListState,
                            contentPadding = PaddingValues(bottom = 24.dp)
                        ) {
                            item(key = part.key) { part.content(shown) }
                        }
                    }
                }
            }
        }
        TaskDragLayer(drag, DragGhostShape) { card ->
            if (card.columnId == TODAY_BLOCKS_FOLDER) {
                val (icon, tint) = blockGhostStyle(card.id, widgetMap[card.id])
                CompactTodayBlockRowBody(icon, tint, card.title, blockCountLabel(card.id))
            } else {
                val isEvent = card.kind == CardKind.EVENT
                val isHabit = card.kind == CardKind.HABIT
                val done = if (isHabit) card.checkedOn(today) else card.completed
                TodayRow(
                    title = card.title,
                    meta = metaFor(card),
                    timeLabel = card.dueMinute?.let { formatClock(it).replace(" ", "") },
                    done = done,
                    shrunk = true,
                    badges = badgesFor(card).filter { it != ZenIcon.Repeat },
                    onClick = {},
                    leading = {
                        when {
                            isEvent -> Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { Glyph(ZenIcon.Calendar, CalendarBlue, 20.dp) }
                            isHabit -> CheckCircle(done, "", habitColor(card)) {}
                            else -> CheckCircle(done, "") {}
                        }
                    }
                )
            }
        }
    }
}

/** Compact 56dp pill shown for every top-level Today block while rearranging blocks. */
@Composable
private fun CompactTodayBlockRow(
    icon: ZenIcon,
    tint: Color,
    title: String,
    countLabel: String?,
    modifier: Modifier = Modifier
) {
    Surface(
        color = TodoCard,
        shape = DragGhostShape,
        border = GlassStroke,
        modifier = modifier.fillMaxWidth().height(56.dp).glassBlur(DragGhostShape)
    ) {
        CompactTodayBlockRowBody(icon, tint, title, countLabel)
    }
}

@Composable
private fun CompactTodayBlockRowBody(icon: ZenIcon, tint: Color, title: String, countLabel: String?) {
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(icon, tint, 18.dp)
        Spacer(Modifier.width(12.dp))
        Text(
            title,
            color = TodoText,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (!countLabel.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            Text(countLabel, color = tint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun blockSentinel(key: String, title: String) = BoardCard(
    id = key,
    workspace = Workspace.TODOS,
    columnId = TODAY_BLOCKS_FOLDER,
    kind = CardKind.NOTE,
    title = title
)

private fun blockGhostStyle(key: String, widget: TodayWidgetSpec?): Pair<ZenIcon, Color> = when {
    key == "brief" -> ZenIcon.Sparkle to TodoBlue
    key.startsWith("widget:") -> (if (widget?.interaction == WidgetInteraction.TALKABLE) ZenIcon.Message else ZenIcon.Sparkle) to TodoBlue
    key == "overdue" -> ZenIcon.Clock to Late
    key == "today" -> ZenIcon.Sun to TodoBlue
    key == "habits" -> ZenIcon.Flame to TodoBlue
    key == "running" -> ZenIcon.Timer to Amber
    key == "important" -> ZenIcon.StarFilled to Amber
    else -> ZenIcon.Calendar to CalendarBlue
}

@Composable
private fun TodaySection(
    title: String,
    count: String?,
    countColor: Color = TodoMuted,
    labelModifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(Modifier.rise().padding(horizontal = 14.dp).padding(bottom = 18.dp)) {
        SectionLabel(title, count, countColor, labelModifier)
        SectionCard(content = content)
    }
}

@Composable
private fun DraggableRowWrap(
    drag: TaskDragState,
    secKey: String,
    rowId: String,
    indexInList: Int,
    firstRowId: String?,
    reportRows: Boolean,
    rowContent: @Composable () -> Unit
) {
    val slotsHere = reportRows && drag.card != null && drag.reorderable && drag.slotPage == secKey
    val lifted = drag.card?.id == rowId
    Column {
        if (indexInList > 0 && !lifted && !(indexInList == 1 && firstRowId == drag.card?.id)) {
            RowDivider()
        }
        if (slotsHere && !lifted) {
            val slotIndex = drag.siblings.indexOf(rowId)
            if (slotIndex >= 0) {
                DropSlot(drag, slotIndex, startOpen = !drag.switched && slotIndex == drag.originSlot)
            }
        }
        rowContent()
    }
}

/** One section of the Today screen: [chip] names it in column mode. */
private class TodayPart(val key: String, val chip: String, val content: @Composable (shown: Boolean) -> Unit)

/** The hairline between today and what comes next. */
@Composable
private fun DayDivider() = HorizontalDivider(Modifier.padding(horizontal = 36.dp, vertical = 14.dp), thickness = 0.5.dp, color = veil(0.20f))

/** A quieter, more compact row for tomorrow and later in the week: same tap, checkbox and long-press behaviour as today's. */
@Composable
private fun UpcomingRow(entry: DayEntry, hasTimes: Boolean, onEdit: (BoardCard) -> Unit, onDelete: (BoardCard) -> Unit, onComplete: (BoardCard) -> Unit, onReopen: (BoardCard) -> Unit) {
    val card = entry.card
    val isEvent = card.kind == CardKind.EVENT
    TodayRow(
        title = card.title,
        meta = metaFor(card, if (isEvent && entry.minute == null) "All day" else null),
        timeLabel = if (!hasTimes) null else entry.minute?.let { formatClock(it).replace(" ", "") } ?: "Anytime",
        done = entry.done, compact = true,
        onClick = { onEdit(card) }, onDelete = { onDelete(card) },
        leading = { if (isEvent) Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { Glyph(ZenIcon.Calendar, CalendarBlue, 18.dp) } else TaskCheck(card, onComplete, onReopen) }
    )
}

@Composable
private fun Panel(modifier: Modifier = Modifier, color: Color = TodoCard, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Surface(color = color, shape = shape, border = GlassStroke, modifier = modifier.fillMaxWidth().glassBlur(shape), content = content)
}


@Composable
private fun Pill(label: String, icon: ZenIcon? = null, onClick: () -> Unit) {
    Box(
        Modifier.padding(start = 8.dp).clip(RoundedCornerShape(12.dp)).background(veil(0.08f)).border(0.75.dp, veil(0.18f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 7.dp)
    ) { MetaLine(label, TodoText, 13.sp, leading = icon, weight = FontWeight.SemiBold) }
}

@Composable
private fun CheckCircle(checked: Boolean, description: String, fill: Color = CalendarBlue, onClick: () -> Unit) {
    val shape = checkShape(checked)
    Box(
        Modifier.size(26.dp).clip(shape).background(if (checked) fill else Color.Transparent)
            .border(1.5.dp, if (checked) fill else TodoMuted.copy(alpha = .6f), shape)
            .clickable(onClick = onClick).semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) { if (checked) Glyph(ZenIcon.Check, if (fill == CalendarBlue) OnFill else Color.White, 15.dp) }
}

/** A task's checkbox: ticks at once, then completes a beat later (through the same handler as every other screen). */
@Composable
private fun TaskCheck(card: BoardCard, onComplete: (BoardCard) -> Unit, onReopen: (BoardCard) -> Unit) {
    val scope = rememberCoroutineScope()
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    var ticking by remember(card.id, card.completed) { mutableStateOf(false) }
    CheckCircle(card.completed || ticking, if (card.completed) "Mark not done" else "Mark done") {
        if (card.completed) onReopen(card)
        else if (!ticking) { ticking = true; haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm); scope.launch { delay(260); onComplete(card) } }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TodayRow(
    title: String,
    meta: String,
    badges: List<ZenIcon> = emptyList(),
    onClick: () -> Unit,
    onDelete: (() -> Unit)? = null,
    leading: @Composable () -> Unit,
    timeLabel: String? = null,
    badge: String? = null,
    metaColor: Color = TodoMuted,
    highlight: Boolean = false,
    done: Boolean = false,
    dim: Boolean = false,
    compact: Boolean = false,
    shrunk: Boolean = false,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier.then(if (compact && !shrunk) Modifier.alpha(.78f) else Modifier)) {
        Row(
            Modifier.fillMaxWidth()
                .then(if (shrunk) Modifier.height(56.dp) else Modifier)
                .background(if (highlight) GlassAccent else Color.Transparent)
                .then(if (onDelete != null) Modifier.combinedClickable(onClick = onClick, onLongClick = { menu = true }) else Modifier)
                .padding(horizontal = 14.dp, vertical = if (shrunk) 0.dp else if (compact) 7.dp else 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!shrunk && timeLabel != null) Column(Modifier.width(66.dp)) {
                Text(timeLabel, color = if (timeLabel == "Anytime") TodoMuted.copy(alpha = .7f) else TodoText, fontSize = 12.sp, maxLines = 1)
                if (badge != null) Text(badge, color = Amber, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = .8.sp)
            }
            leading()
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(
                    title, color = if (done || dim) TodoMuted else TodoText, fontSize = if (compact) 15.sp else 17.sp, lineHeight = if (compact) 20.sp else 22.sp,
                    maxLines = if (shrunk) 1 else 2, overflow = TextOverflow.Ellipsis,
                    textDecoration = if (done) TextDecoration.LineThrough else null
                )
                if (!shrunk && (meta.isNotEmpty() || badges.isNotEmpty())) MetaLine(meta, metaColor, 13.sp, Modifier.padding(top = 2.dp), badges = badges)
            }
            if (!shrunk) trailing?.invoke()
        }
        if (onDelete != null) {
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Delete", color = Danger) }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun AllClear(modifier: Modifier) {
    Column(modifier.rise().fillMaxWidth().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Glyph(ZenIcon.Sun, TodoBlue, 40.dp, modifier = Modifier.breathe())
        Spacer(Modifier.height(18.dp))
        Text("All clear for today", color = TodoText, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(7.dp))
        Text("Tap + to add a task, event or habit", color = TodoMuted, fontSize = 15.sp)
    }
}
