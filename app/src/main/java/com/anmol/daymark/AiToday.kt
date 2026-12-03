package com.anmol.daymark

import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The AI brief at the top of Today: a few calm sentences on what the day holds and a sensible order to take it in.
 * It's written from the same agenda the screen shows, kept for the day, and marked out of date when the agenda changes.
 */
internal object TodayBrief {
    private const val PREFS = "daymark_ai"

    val system = """
        You write the daily brief at the top of the Today screen in Daymark, a personal planner app.
        You get the user's agenda for today. Write a calm, scannable brief addressing them as "you" using clean markdown:
        - Start with 1 short sentence giving the overall shape of the day.
        - Then add only the sections that apply, using `###` headings and concise `- ` bullets (at most 3–4 bullets per section):
          ### Schedule (key timed events/tasks, e.g. `- **09:00 AM** — Data Structure Lab (120 min)`)
          ### Focus (anything overdue, important untimed tasks, or habits, and a sensible order)
          ### Free stretches (main open windows for deep work or rest; mention tomorrow in 1 bullet only if prep is needed today)
        Use **bold** sparingly for times and key priorities. Keep every bullet short and easy to scan—never write a long wall of text.
        Use only what is in the agenda; never invent tasks, times or details. If the day is empty, reply kindly in one short sentence with no headings.
        No emoji, no `#` or `##` headings, and use times as given.
    """.trimIndent()

    /** The agenda as plain lines for the model. Private items never reach Today, so none are included. */
    fun agendaText(agenda: TodayAgenda, today: Long, nowMinute: Int): String = buildString {
        fun time(minute: Int?) = minute?.let { formatClock(it) } ?: "any time"
        fun DayEntry.line(): String {
            val c = card
            val kind = when (c.kind) { CardKind.EVENT -> "event"; CardKind.HABIT -> "habit"; else -> "task" }
            val extras = listOfNotNull(
                if (c.durationMinutes > 0 && minute != null) "${c.durationMinutes} min" else null,
                if (c.important) "important" else null,
                if (done) "done" else null,
                c.details.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() && c.kind != CardKind.NOTE }?.take(120)?.let { "note: $it" }
            )
            return "- ${time(minute)}: ${c.title} ($kind${extras.joinToString("") { ", $it" }})"
        }
        appendLine("Today is " + LocalDate.ofEpochDay(today).format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH)) + ". It is now ${formatClock(nowMinute)}.")
        if (agenda.overdue.isNotEmpty()) {
            appendLine("\nOverdue:")
            agenda.overdue.forEach { appendLine("- ${it.title} (due ${today - (it.dueDay ?: today)} day(s) ago${if (it.important) ", important" else ""})") }
        }
        appendLine("\nToday:")
        val day = agenda.timed + agenda.untimed
        if (day.isEmpty()) appendLine("- nothing scheduled") else day.forEach { appendLine(it.line()) }
        if (agenda.habits.isNotEmpty()) {
            appendLine("\nHabits:")
            agenda.habits.forEach { appendLine("- ${it.card.title}${it.minute?.let { m -> " at ${formatClock(m)}" } ?: ""}${if (it.done) " (done)" else ""}") }
        }
        if (agenda.important.isNotEmpty()) {
            appendLine("\nImportant, no date:")
            agenda.important.forEach { appendLine("- ${it.title}") }
        }
        if (agenda.running.isNotEmpty()) appendLine("\nTimer running: " + agenda.running.joinToString { it.title })
        if (agenda.tomorrow.isNotEmpty()) {
            appendLine("\nTomorrow:")
            agenda.tomorrow.forEach { appendLine(it.line()) }
        }
    }

    /** Only the items and their state, not the clock, so the brief isn't marked stale every minute. */
    fun fingerprint(agenda: TodayAgenda): Int = listOf(
        agenda.overdue.map { it.id },
        (agenda.timed + agenda.untimed + agenda.habits + agenda.tomorrow).map { it.card.id + it.done + it.minute + it.card.title },
        agenda.important.map { it.id }
    ).hashCode()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun saved(context: Context, today: Long): Pair<String, Int>? {
        val p = prefs(context)
        if (p.getLong("brief_day", -1) != today) return null
        val text = p.getString("brief_text", null) ?: return null
        return text to p.getInt("brief_print", 0)
    }
    fun save(context: Context, today: Long, text: String, print: Int) =
        prefs(context).edit().putLong("brief_day", today).putString("brief_text", text).putInt("brief_print", print).apply()
}

@Composable
internal fun TodayBriefCard(agenda: TodayAgenda, today: Long, nowMinute: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Ai.load(context)
    if (Ai.brief == BriefMode.OFF || !Ai.enabled) return
    val scope = rememberCoroutineScope()
    val print = remember(agenda) { TodayBrief.fingerprint(agenda) }
    val saved = remember(today) { TodayBrief.saved(context, today) }
    var text by remember(today) { mutableStateOf(saved?.first.orEmpty()) }
    var writtenFor by remember(today) { mutableStateOf(saved?.second) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<AiStatus?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun write() {
        if (working) return
        val problem = Ai.problem(context)
        if (problem != null) { error = problem; return }
        working = true; error = null; status = null
        val input = TodayBrief.agendaText(agenda, today, nowMinute)
        val forPrint = print
        val previous = text
        text = ""
        job = scope.launch {
            val buffer = StringBuilder()
            runCatching {
                Ai.stream(context, TodayBrief.system, listOf(AiTurn(true, input)), maxTokens = 550,
                    onStatus = { st -> scope.launch(Dispatchers.Main) { status = st } }) { piece ->
                    synchronized(buffer) { buffer.append(piece) }
                    scope.launch(Dispatchers.Main) { text = synchronized(buffer) { buffer.toString() }.trim() }
                }
            }.onSuccess { full ->
                text = full.trim()
                writtenFor = forPrint
                withContext(Dispatchers.IO) { TodayBrief.save(context, today, text, forPrint) }
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                error = it.message ?: "Couldn't write the brief."
                if (status !is AiStatus.Done) status = null
                if (text.isBlank()) text = previous
            }
            working = false
        }
    }
    // Automatic: write one when there's none for today yet, once per opening.
    LaunchedEffect(today) { if (Ai.brief == BriefMode.AUTO && text.isBlank() && Ai.problem(context) == null) write() }

    val stale = text.isNotBlank() && writtenFor != print && !working
    SectionCard(modifier.padding(horizontal = 14.dp).padding(bottom = 18.dp)) {
        Column(Modifier.fillMaxWidth().clickable(enabled = !working && text.isBlank()) { write() }.padding(16.dp).animateContentSize(spring(stiffness = 500f))) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Glyph(ZenIcon.Sparkle, TodoBlue, 18.dp)
                Text(
                    if (text.isBlank() && !working) "Plan my day" else "Your day",
                    color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 10.dp).weight(1f)
                )
                if (working) Text("Writing…", color = TodoMuted, fontSize = 12.sp)
                else if (text.isNotBlank()) Box(
                    Modifier.size(30.dp).clip(CircleShape).background(if (stale) GlassAccent else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable { write() }.semantics { contentDescription = "Write the brief again" },
                    contentAlignment = Alignment.Center
                ) { Glyph(ZenIcon.Repeat, if (stale) TodoText else TodoMuted, 16.dp) }
            }
            when {
                text.isNotBlank() -> AiMarkdown(text, Modifier.padding(top = 10.dp))
                !working -> Text("A short brief of what's on today and a good order to take it in.", color = TodoMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            }
            if (stale) Text("Your agenda changed since this was written. Tap ↻ to update it.", color = TodoMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            if (Ai.mode == AiMode.LOCAL) AiStatusLine(status, Modifier.padding(top = 8.dp))
            error?.let { Text(it, color = Danger, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
            if (text.isNotBlank() && !working) Text(Ai.sourceLabel(context), color = TodoMuted, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp).alpha(.7f))
        }
    }
}
