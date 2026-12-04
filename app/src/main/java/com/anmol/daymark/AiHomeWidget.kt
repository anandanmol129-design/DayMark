package com.anmol.daymark

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class AiWidgetLineKind {
    HEADLINE, SUMMARY, STATS, SECTION, ITEM, SUBITEM
}

internal data class AiWidgetLine(
    val text: String,
    val kind: AiWidgetLineKind
)

/**
 * Pure-Kotlin renderer turning any built-in Today AI widget's `data.json` into crisp lines
 * for Android home screen widgets and Compose setup previews.
 */
internal object AiHomeWidgetData {

    fun linesOf(spec: TodayWidgetSpec, dataJson: String?): List<AiWidgetLine> {
        val raw = dataJson?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            val obj = JSONObject(raw)
            when (spec.templateId) {
                BuiltInWidgets.MAIL_SUMMARY -> mailLines(obj)
                BuiltInWidgets.DAY_MOMENTUM -> momentumLines(obj)
                BuiltInWidgets.FEED_DIGEST -> feedLines(obj)
                BuiltInWidgets.ACTION_PLANNER -> actionPlanLines(obj)
                else -> genericLines(obj)
            }
        }.getOrDefault(emptyList())
    }

    private fun mailLines(obj: JSONObject): List<AiWidgetLine> = buildList {
        addHeadAndSummary(obj)
        val act = obj.optJSONArray("actionNeeded") ?: JSONArray()
        val upd = obj.optJSONArray("updates") ?: JSONArray()
        val low = obj.optJSONArray("lowPriority") ?: JSONArray()
        val counts = obj.optJSONObject("counts")
        val aCount = counts?.optInt("action", act.length()) ?: act.length()
        val uCount = counts?.optInt("updates", upd.length()) ?: upd.length()
        val lCount = counts?.optInt("low", low.length()) ?: low.length()
        add(AiWidgetLine("Action: $aCount  ·  Updates: $uCount  ·  Low: $lCount", AiWidgetLineKind.STATS))

        if (act.length() > 0) {
            add(AiWidgetLine("ACTION NEEDED", AiWidgetLineKind.SECTION))
            for (i in 0 until act.length().coerceAtMost(8)) {
                val it = act.optJSONObject(i) ?: continue
                val sender = it.optString("sender", "").trim()
                val subject = it.optString("subject", "").trim()
                val title = listOf(sender, subject).filter { s -> s.isNotEmpty() }.joinToString(" — ")
                if (title.isNotEmpty()) add(AiWidgetLine("• $title", AiWidgetLineKind.ITEM))
                val takeaway = it.optString("takeaway", "").trim()
                if (takeaway.isNotEmpty()) add(AiWidgetLine("  $takeaway", AiWidgetLineKind.SUBITEM))
            }
        }
        if (upd.length() > 0) {
            add(AiWidgetLine("UPDATES", AiWidgetLineKind.SECTION))
            for (i in 0 until upd.length().coerceAtMost(6)) {
                val it = upd.optJSONObject(i) ?: continue
                val sender = it.optString("sender", "").trim()
                val subject = it.optString("subject", "").trim()
                val title = listOf(sender, subject).filter { s -> s.isNotEmpty() }.joinToString(" — ")
                if (title.isNotEmpty()) add(AiWidgetLine("• $title", AiWidgetLineKind.ITEM))
                val takeaway = it.optString("takeaway", "").trim()
                if (takeaway.isNotEmpty()) add(AiWidgetLine("  $takeaway", AiWidgetLineKind.SUBITEM))
            }
        }
    }

    private fun momentumLines(obj: JSONObject): List<AiWidgetLine> = buildList {
        addHeadAndSummary(obj)
        val pct = obj.optInt("progressPercent", 0).coerceIn(0, 100)
        val done = obj.optInt("completedCount", 0)
        val total = obj.optInt("totalCount", 0)
        val overdue = obj.optInt("overdueCount", 0)
        val hDone = obj.optInt("habitsDone", 0)
        val hTot = obj.optInt("habitsTotal", 0)
        val parts = buildList {
            add("$pct%")
            add("Tasks $done/$total")
            add("Habits $hDone/$hTot")
            if (overdue > 0) add("Overdue $overdue")
        }
        add(AiWidgetLine(parts.joinToString("  ·  "), AiWidgetLineKind.STATS))

        obj.optJSONObject("nextAnchor")?.let { anchor ->
            val title = anchor.optString("title", "").trim()
            if (title.isNotEmpty()) {
                add(AiWidgetLine("NEXT ANCHOR", AiWidgetLineKind.SECTION))
                val meta = listOf(
                    anchor.optString("time", "").trim(),
                    anchor.optString("duration", "").trim()
                ).filter { it.isNotEmpty() }.joinToString(" · ")
                add(AiWidgetLine(if (meta.isNotEmpty()) "$title ($meta)" else title, AiWidgetLineKind.ITEM))
            }
        }

        val nextStep = obj.optString("nextStep", "").trim()
        if (nextStep.isNotEmpty()) {
            add(AiWidgetLine("NEXT STEP", AiWidgetLineKind.SECTION))
            add(AiWidgetLine(nextStep, AiWidgetLineKind.SUBITEM))
        }
    }

    private fun feedLines(obj: JSONObject): List<AiWidgetLine> = buildList {
        addHeadAndSummary(obj)
        val items = obj.optJSONArray("items") ?: JSONArray()
        for (i in 0 until items.length().coerceAtMost(10)) {
            val it = items.optJSONObject(i) ?: continue
            val source = it.optString("source", "").trim()
            val title = it.optString("title", "").trim()
            val head = if (source.isNotEmpty() && title.isNotEmpty()) "[$source] $title" else title.ifEmpty { source }
            if (head.isNotEmpty()) add(AiWidgetLine(head, AiWidgetLineKind.ITEM))
            val take = it.optString("takeaway", "").trim()
            if (take.isNotEmpty()) add(AiWidgetLine(take, AiWidgetLineKind.SUBITEM))
        }
    }

    private fun actionPlanLines(obj: JSONObject): List<AiWidgetLine> = buildList {
        addHeadAndSummary(obj)
        val prios = obj.optJSONArray("priorities") ?: JSONArray()
        if (prios.length() > 0) {
            add(AiWidgetLine("TOP PRIORITIES", AiWidgetLineKind.SECTION))
            for (i in 0 until prios.length().coerceAtMost(6)) {
                val p = prios.optJSONObject(i) ?: continue
                val title = p.optString("title", "").trim()
                val tag = p.optString("tag", "").trim()
                if (title.isNotEmpty()) {
                    val label = if (tag.isNotEmpty()) "${i + 1}. $title [$tag]" else "${i + 1}. $title"
                    add(AiWidgetLine(label, AiWidgetLineKind.ITEM))
                }
                val reason = p.optString("reason", "").trim()
                if (reason.isNotEmpty()) add(AiWidgetLine("  $reason", AiWidgetLineKind.SUBITEM))
            }
        }
        val wins = obj.optJSONArray("quickWins") ?: JSONArray()
        if (wins.length() > 0) {
            add(AiWidgetLine("QUICK WINS", AiWidgetLineKind.SECTION))
            for (i in 0 until wins.length().coerceAtMost(5)) {
                val w = wins.optString(i, "").trim()
                if (w.isNotEmpty()) add(AiWidgetLine("• $w", AiWidgetLineKind.ITEM))
            }
        }
        val headsUp = obj.optString("headsUp", "").trim()
        if (headsUp.isNotEmpty()) {
            add(AiWidgetLine("HEADS-UP", AiWidgetLineKind.SECTION))
            add(AiWidgetLine(headsUp, AiWidgetLineKind.SUBITEM))
        }
    }

    private fun genericLines(obj: JSONObject): List<AiWidgetLine> = buildList {
        addHeadAndSummary(obj)
        val stats = obj.optJSONArray("stats")
        if (stats != null && stats.length() > 0) {
            val parts = (0 until stats.length()).mapNotNull { i ->
                val s = stats.optJSONObject(i) ?: return@mapNotNull null
                val l = s.optString("label", "").trim()
                val v = s.optString("value", "").trim()
                if (l.isNotEmpty() || v.isNotEmpty()) "$l $v".trim() else null
            }
            if (parts.isNotEmpty()) add(AiWidgetLine(parts.joinToString("  ·  "), AiWidgetLineKind.STATS))
        }
        val sections = obj.optJSONArray("sections") ?: obj.optJSONArray("groups")
        if (sections != null) {
            for (i in 0 until sections.length().coerceAtMost(5)) {
                val sec = sections.optJSONObject(i) ?: continue
                val title = sec.optString("title", sec.optString("name", "")).trim()
                if (title.isNotEmpty()) add(AiWidgetLine(title.uppercase(Locale.ROOT), AiWidgetLineKind.SECTION))
                addGenericItems(sec.optJSONArray("items"))
            }
        }
        addGenericItems(obj.optJSONArray("items"))
    }

    private fun MutableList<AiWidgetLine>.addHeadAndSummary(obj: JSONObject) {
        val headline = obj.optString("headline", obj.optString("title", "")).trim()
        val summary = obj.optString("summary", obj.optString("subtitle", "")).trim()
        if (headline.isNotEmpty()) add(AiWidgetLine(headline, AiWidgetLineKind.HEADLINE))
        if (summary.isNotEmpty()) add(AiWidgetLine(summary, AiWidgetLineKind.SUMMARY))
    }

    private fun MutableList<AiWidgetLine>.addGenericItems(items: JSONArray?) {
        if (items == null) return
        for (i in 0 until items.length().coerceAtMost(8)) {
            val raw = items.opt(i) ?: continue
            if (raw is String) {
                val t = raw.trim()
                if (t.isNotEmpty()) add(AiWidgetLine("• $t", AiWidgetLineKind.ITEM))
            } else if (raw is JSONObject) {
                val title = raw.optString("title", raw.optString("subject", raw.optString("name", ""))).trim()
                if (title.isNotEmpty()) add(AiWidgetLine("• $title", AiWidgetLineKind.ITEM))
                val sub = raw.optString("summary", raw.optString("takeaway", raw.optString("detail", ""))).trim()
                if (sub.isNotEmpty()) add(AiWidgetLine("  $sub", AiWidgetLineKind.SUBITEM))
            }
        }
    }
}

/**
 * Home-screen AI widget: displays one configured Today AI widget's cached summary, stats, and items
 * natively in RemoteViews with a one-tap refresh button and tap-to-open into DayMark.
 */
class AiHomeWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, widgetIds: IntArray) {
        widgetIds.forEach { update(context, manager, it) }
    }

    override fun onDeleted(context: Context, widgetIds: IntArray) {
        widgetIds.forEach {
            WidgetActions.putString(context, it, PREF_AI_WIDGET_ID, null)
            WidgetLook.forget(context, it)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_REFRESH) return
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return

        val appCtx = context.applicationContext
        val manager = AppWidgetManager.getInstance(appCtx)
        val spec = specFor(appCtx, appWidgetId) ?: run {
            update(appCtx, manager, appWidgetId)
            return
        }

        // Show immediate "Updating…" state on the widget header.
        update(appCtx, manager, appWidgetId, refreshing = true)

        val pending = goAsync()
        refreshScope.launch {
            try {
                Ai.load(appCtx)
                Look.load(appCtx)
                val snapshot = BoardStore(appCtx).load()
                val now = LocalDateTime.now()
                val today = now.toLocalDate().toEpochDay()
                val nowMinute = now.hour * 60 + now.minute
                val agenda = todayAgenda(snapshot, today, nowMinute)
                val sourceText = WidgetSources.gather(
                    context = appCtx,
                    snapshot = snapshot,
                    agenda = agenda,
                    today = today,
                    nowMinute = nowMinute,
                    includeDaymark = spec.includeDaymark,
                    includeNotifications = spec.includeNotifications,
                    notificationFilter = spec.notificationFilter,
                    feeds = spec.feeds,
                    manualContext = spec.manualContext,
                    includeGmail = spec.includeGmail,
                    gmailQuery = spec.gmailQuery,
                    mcpServerIds = spec.mcpServerIds,
                    mcpRefreshCalls = spec.mcpRefreshCalls
                )
                TodayWidgetRunner.refreshWidgetData(
                    context = appCtx,
                    spec = spec,
                    sourceText = sourceText,
                    light = Look.light,
                    accent = Look.accent
                )
            } finally {
                refresh(appCtx)
                pending.finish()
            }
        }
    }

    companion object {
        const val PREF_AI_WIDGET_ID = "ai_widget"
        private const val ACTION_REFRESH = "com.anmol.daymark.widget.AI_REFRESH"
        private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            manager.getAppWidgetIds(ComponentName(context, AiHomeWidgetProvider::class.java))
                .forEach { update(context, manager, it) }
        }

        internal fun specFor(context: Context, widgetId: Int): TodayWidgetSpec? {
            TodayWidgetStore.load(context)
            val savedId = WidgetActions.string(context, widgetId, PREF_AI_WIDGET_ID)
            val all = TodayWidgetStore.list(context)
            return savedId?.let { id -> all.firstOrNull { it.id == id } } ?: all.firstOrNull()
        }

        fun update(
            context: Context,
            manager: AppWidgetManager,
            widgetId: Int,
            refreshing: Boolean = false
        ) {
            WidgetLook.begin(context, widgetId, WidgetKind.AI)
            val spec = specFor(context, widgetId)
            val size = WidgetActions.sizeFor(context, widgetId)
            val views = RemoteViews(context.packageName, WidgetLook.layout(context, R.layout.widget_ai))

            views.setTextViewText(R.id.ai_title, spec?.title?.ifBlank { "AI Widget" } ?: "AI Widget")
            views.setTextViewTextSize(R.id.ai_title, TypedValue.COMPLEX_UNIT_SP, size.headerSp)

            val meta = when {
                refreshing -> "Updating…"
                spec == null -> "Tap ⋮ to choose"
                !spec.lastError.isNullOrBlank() -> spec.lastError
                spec.lastUpdatedAt > 0L -> "Updated ${formatTime(spec.lastUpdatedAt)}"
                else -> "Tap ↻ to load"
            }
            views.setTextViewText(R.id.ai_meta, meta)

            views.setOnClickPendingIntent(
                R.id.ai_open,
                WidgetActions.openApp(context, widgetId, 1, WidgetActions.TODAY_OPEN, spec?.id.orEmpty())
            )
            views.setOnClickPendingIntent(
                R.id.ai_refresh,
                PendingIntent.getBroadcast(
                    context,
                    widgetId * 10 + 2,
                    Intent(context, AiHomeWidgetProvider::class.java)
                        .setAction(ACTION_REFRESH)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            views.setOnClickPendingIntent(
                R.id.ai_menu,
                PendingIntent.getActivity(
                    context,
                    widgetId * 10 + 3,
                    Intent(context, WidgetSetupActivity::class.java)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

            val dataJson = spec?.let { TodayWidgetStore.readData(context, it.id) }
            val lines = if (spec != null) AiHomeWidgetData.linesOf(spec, dataJson) else emptyList()

            views.setTextViewText(
                R.id.ai_empty,
                when {
                    spec == null -> "No AI widgets yet. Add one in Settings › AI › Today widgets, then tap ⋮."
                    refreshing -> "Updating ${spec.title}…"
                    else -> "No data yet. Tap ↻ to refresh ${spec.title}."
                }
            )
            views.setPendingIntentTemplate(
                R.id.ai_lines,
                WidgetActions.openApp(context, widgetId, 4, WidgetActions.TODAY_OPEN, spec?.id.orEmpty(), mutable = true)
            )

            val primaryColor = WidgetLook.pick(0xFFF1F1F2.toInt(), 0xFF221A16.toInt())
            val mutedColor = WidgetLook.pick(0xFFC4C9DC.toInt(), 0xFF75685F.toInt())
            val items = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(1)
            lines.take(40).forEachIndexed { idx, line ->
                val row = RemoteViews(context.packageName, WidgetLook.layout(context, R.layout.widget_ai_line))
                val bold = line.kind == AiWidgetLineKind.HEADLINE || line.kind == AiWidgetLineKind.SECTION || line.kind == AiWidgetLineKind.STATS
                val text: CharSequence = if (bold) {
                    SpannableString(line.text).apply {
                        setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                } else {
                    line.text
                }
                row.setTextViewText(R.id.ai_line, text)
                val sp = when (line.kind) {
                    AiWidgetLineKind.HEADLINE -> size.taskSp + 0.5f
                    AiWidgetLineKind.SECTION -> (size.taskSp - 3f).coerceAtLeast(10.5f)
                    AiWidgetLineKind.SUBITEM, AiWidgetLineKind.SUMMARY -> (size.taskSp - 1.5f).coerceAtLeast(11.5f)
                    else -> size.taskSp - 0.5f
                }
                row.setTextViewTextSize(R.id.ai_line, TypedValue.COMPLEX_UNIT_SP, sp)
                val color = when (line.kind) {
                    AiWidgetLineKind.SECTION, AiWidgetLineKind.STATS -> WidgetLook.accentInk
                    AiWidgetLineKind.SUMMARY, AiWidgetLineKind.SUBITEM -> mutedColor
                    else -> primaryColor
                }
                row.setTextColor(R.id.ai_line, color)
                row.setOnClickFillInIntent(R.id.ai_line, Intent())
                items.addItem(idx.toLong(), row)
            }
            views.setRemoteAdapter(R.id.ai_lines, items.build())
            views.setEmptyView(R.id.ai_lines, R.id.ai_empty)
            manager.updateAppWidget(widgetId, views)
        }

        private fun formatTime(millis: Long): String {
            val zone = ZoneId.systemDefault()
            val zdt = Instant.ofEpochMilli(millis).atZone(zone)
            return if (zdt.toLocalDate() == LocalDate.now(zone)) {
                zdt.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))
            } else {
                zdt.format(DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH))
            }
        }
    }
}
