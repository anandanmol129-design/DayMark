package com.anmol.daymark

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

/** Whether a Today AI widget is display-only or supports conversational follow-ups. */
internal enum class WidgetInteraction(val label: String) {
    STATIC("Static"),
    TALKABLE("Talkable")
}

/** When a Today AI widget should automatically refresh its data from its configured sources. */
internal enum class WidgetRefresh(val label: String) {
    MANUAL("On tap"),
    DAILY("Daily"),
    ON_OPEN("On open")
}

/** Persistent specification and status of one custom AI widget on Today. */
internal data class TodayWidgetSpec(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val prompt: String,
    val interaction: WidgetInteraction = WidgetInteraction.TALKABLE,
    val refresh: WidgetRefresh = WidgetRefresh.DAILY,
    val includeDaymark: Boolean = false,
    val includeNotifications: Boolean = false,
    val notificationFilter: String = "mail",
    val includeGmail: Boolean = false,
    val gmailQuery: String = "newer_than:1d",
    val mcpServerIds: List<String> = emptyList(),
    val mcpRefreshCalls: List<McpRefreshCall> = emptyList(),
    val feeds: List<WidgetFeedSource> = emptyList(),
    val manualContext: String = "",
    val dataSchema: String = "",
    val lastUpdatedAt: Long = 0L,
    val lastUpdatedDay: Long = -1L,
    val lastError: String? = null,
    val pinnedHeightDp: Int = 180,
    val order: Int = 0,
    val onToday: Boolean = true
)

/** One turn in a talkable widget's persistent conversation history. */
internal data class WidgetChatMessage(
    val fromUser: Boolean,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val updatedWidget: Boolean = false,
    val toolLabels: List<String> = emptyList()
)

/** Starter template shown when creating a new Today AI widget. */
internal data class WidgetPreset(
    val name: String,
    val subtitle: String,
    val spec: TodayWidgetSpec
)

internal val PRESETS: List<WidgetPreset> = listOf(
    WidgetPreset(
        name = "Daily Mail Summary",
        subtitle = "Digest of your Gmail inbox or mail alerts with live follow-ups",
        spec = TodayWidgetSpec(
            title = "Mail Summary",
            prompt = "Group recent emails and mail alerts into Action Needed, Updates, and Low Priority. Show sender, subject, key takeaway, and counts.",
            interaction = WidgetInteraction.TALKABLE,
            refresh = WidgetRefresh.DAILY,
            includeNotifications = true,
            notificationFilter = "mail",
            includeGmail = true,
            gmailQuery = "newer_than:1d"
        )
    ),
    WidgetPreset(
        name = "Daily Feed Digest",
        subtitle = "Clean highlights from your subscribed RSS, Atom, or JSON feeds",
        spec = TodayWidgetSpec(
            title = "Feed Digest",
            prompt = "Summarize the latest items from my feeds into crisp headlines with source tags, one-line takeaways, and tap-to-open links.",
            interaction = WidgetInteraction.STATIC,
            refresh = WidgetRefresh.DAILY,
            feeds = emptyList()
        )
    ),
    WidgetPreset(
        name = "Day Momentum",
        subtitle = "Live view of today's pacing, focus blocks, and overdue items",
        spec = TodayWidgetSpec(
            title = "Day Momentum",
            prompt = "Show my progress for today: completion ring or progress bar, next timed anchor, overdue count, and a gentle suggested next step.",
            interaction = WidgetInteraction.TALKABLE,
            refresh = WidgetRefresh.ON_OPEN,
            includeDaymark = true
        )
    ),
    WidgetPreset(
        name = "Custom Widget",
        subtitle = "Start blank with your own prompt, sources, and layout",
        spec = TodayWidgetSpec(
            title = "",
            prompt = "",
            interaction = WidgetInteraction.TALKABLE,
            refresh = WidgetRefresh.MANUAL
        )
    )
)

/**
 * File-backed storage for Today AI widgets under `filesDir/today-widgets/<id>/`.
 * Each widget folder keeps `meta.json`, `template.html`, `data.json`, `preview.html`, and `chat.json`.
 */
internal object TodayWidgetStore {
    private const val DIR_NAME = "today-widgets"
    private const val META_FILE = "meta.json"
    private const val TEMPLATE_FILE = "template.html"
    private const val DATA_FILE = "data.json"
    private const val PREVIEW_FILE = "preview.html"
    private const val CHAT_FILE = "chat.json"

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Bumped on every store mutation so Compose UI re-reads the widget list and previews. */
    var version by mutableStateOf(0)
        private set

    private fun rootDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    private fun safeId(id: String): String =
        id.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "widget" }

    private fun widgetDir(context: Context, id: String): File =
        File(rootDir(context), safeId(id))

    private fun bumpVersion() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            version++
        } else {
            mainHandler.post { version++ }
        }
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun readOptional(file: File): String? =
        if (file.isFile) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null

    /** Ensures the storage root exists. Safe to call repeatedly. */
    fun load(context: Context) {
        synchronized(lock) {
            rootDir(context)
        }
    }

    /** Returns all saved widgets sorted by [TodayWidgetSpec.order] then title. */
    fun list(context: Context): List<TodayWidgetSpec> = synchronized(lock) {
        val dirs = rootDir(context).listFiles()?.filter { it.isDirectory } ?: return emptyList()
        dirs.mapNotNull { dir ->
            readOptional(File(dir, META_FILE))?.let(::decodeSpec)
        }.sortedWith(compareBy<TodayWidgetSpec>({ it.order }, { it.title.lowercase(Locale.ROOT) }))
    }

    /** Returns saved widgets enabled on Today sorted by [TodayWidgetSpec.order] then title. */
    fun listOnToday(context: Context): List<TodayWidgetSpec> = list(context).filter { it.onToday }

    /** Returns the widget spec for [id], or null if missing/corrupt. */
    fun get(context: Context, id: String): TodayWidgetSpec? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), META_FILE))?.let(::decodeSpec)
    }

    /** Inserts or updates [spec]'s metadata on disk and bumps [version]. */
    fun upsert(context: Context, spec: TodayWidgetSpec) {
        synchronized(lock) {
            val dir = widgetDir(context, spec.id).apply { mkdirs() }
            writeAtomic(File(dir, META_FILE), encodeSpec(spec).toString())
        }
        bumpVersion()
    }

    /** Updates whether widget [id] is shown on Today and bumps [version]. */
    fun setOnToday(context: Context, id: String, onToday: Boolean) {
        val changed = synchronized(lock) {
            val metaFile = File(widgetDir(context, id), META_FILE)
            val current = readOptional(metaFile)?.let(::decodeSpec) ?: return@synchronized false
            if (current.onToday == onToday) return@synchronized false
            writeAtomic(metaFile, encodeSpec(current.copy(onToday = onToday)).toString())
            true
        }
        if (changed) bumpVersion()
    }

    /** Updates `order` for widgets in [orderedIds], preserving remaining widgets after them, and bumps [version]. */
    fun reorder(context: Context, orderedIds: List<String>) {
        val changed = synchronized(lock) {
            val all = list(context)
            if (all.isEmpty()) return@synchronized false
            val presentIds = all.mapTo(HashSet(all.size)) { it.id }
            val orderById = HashMap<String, Int>(all.size)
            var nextOrder = 0
            orderedIds.forEach { id ->
                if (id in presentIds && id !in orderById) {
                    orderById[id] = nextOrder++
                }
            }
            all.forEach { spec ->
                if (spec.id !in orderById) {
                    orderById[spec.id] = nextOrder++
                }
            }
            var anyChanged = false
            all.forEach { spec ->
                val targetOrder = orderById[spec.id] ?: spec.order
                if (spec.order != targetOrder) {
                    val metaFile = File(widgetDir(context, spec.id), META_FILE)
                    writeAtomic(metaFile, encodeSpec(spec.copy(order = targetOrder)).toString())
                    anyChanged = true
                }
            }
            anyChanged
        }
        if (changed) bumpVersion()
    }

    /** Deletes a widget folder and all its cached artifacts. */
    fun delete(context: Context, id: String) {
        synchronized(lock) {
            widgetDir(context, id).deleteRecursively()
        }
        bumpVersion()
    }

    fun readTemplate(context: Context, id: String): String? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), TEMPLATE_FILE))
    }

    /** Saves [templateHtml] and updates [TodayWidgetSpec.dataSchema] if [schema] is non-blank. */
    fun saveTemplate(context: Context, id: String, templateHtml: String, schema: String) {
        synchronized(lock) {
            val dir = widgetDir(context, id).apply { mkdirs() }
            writeAtomic(File(dir, TEMPLATE_FILE), templateHtml)
            val metaFile = File(dir, META_FILE)
            val current = readOptional(metaFile)?.let(::decodeSpec)
            if (current != null && schema.isNotBlank() && current.dataSchema != schema) {
                writeAtomic(metaFile, encodeSpec(current.copy(dataSchema = schema)).toString())
            }
        }
        bumpVersion()
    }

    fun readData(context: Context, id: String): String? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), DATA_FILE))
    }

    /** Persists [dataJson], rebuilds `preview.html` for the active theme, and bumps [version]. */
    fun saveDataAndPreview(context: Context, id: String, dataJson: String, light: Boolean, accent: Accent) {
        synchronized(lock) {
            val dir = widgetDir(context, id).apply { mkdirs() }
            writeAtomic(File(dir, DATA_FILE), dataJson)
            val template = readOptional(File(dir, TEMPLATE_FILE)) ?: TodayWidgetSkill.FALLBACK_TEMPLATE
            val spec = readOptional(File(dir, META_FILE))?.let(::decodeSpec)
            val talkable = spec?.interaction == WidgetInteraction.TALKABLE
            val preview = TodayWidgetSkill.buildPreviewHtml(
                templateHtml = template,
                dataJson = dataJson,
                themeCss = TodayWidgetSkill.themeCss(light, accent),
                talkable = talkable
            )
            writeAtomic(File(dir, PREVIEW_FILE), preview)
        }
        bumpVersion()
    }

    fun readPreviewHtml(context: Context, id: String): String? = synchronized(lock) {
        readOptional(File(widgetDir(context, id), PREVIEW_FILE))
    }

    /** Rebuilds `preview.html` from saved `template.html` and `data.json`, or returns null if not yet built. */
    fun rebuildPreview(context: Context, id: String, light: Boolean, accent: Accent): String? {
        val html = synchronized(lock) {
            val dir = widgetDir(context, id)
            val data = readOptional(File(dir, DATA_FILE)) ?: return@synchronized null
            val template = readOptional(File(dir, TEMPLATE_FILE)) ?: TodayWidgetSkill.FALLBACK_TEMPLATE
            val spec = readOptional(File(dir, META_FILE))?.let(::decodeSpec)
            val talkable = spec?.interaction == WidgetInteraction.TALKABLE
            val preview = TodayWidgetSkill.buildPreviewHtml(
                templateHtml = template,
                dataJson = data,
                themeCss = TodayWidgetSkill.themeCss(light, accent),
                talkable = talkable
            )
            writeAtomic(File(dir, PREVIEW_FILE), preview)
            preview
        }
        if (html != null) bumpVersion()
        return html
    }

    /**
     * Persists measured WebView height quietly without bumping [version] so live resize callbacks
     * do not trigger unnecessary list recompositions.
     */
    fun updateHeight(context: Context, id: String, heightDp: Int) {
        val clamped = heightDp.coerceIn(64, 960)
        synchronized(lock) {
            val metaFile = File(widgetDir(context, id), META_FILE)
            val current = readOptional(metaFile)?.let(::decodeSpec) ?: return
            if (kotlin.math.abs(current.pinnedHeightDp - clamped) <= 2) return
            writeAtomic(metaFile, encodeSpec(current.copy(pinnedHeightDp = clamped)).toString())
        }
    }

    fun loadChat(context: Context, id: String): List<WidgetChatMessage> = synchronized(lock) {
        val raw = readOptional(File(widgetDir(context, id), CHAT_FILE)) ?: return emptyList()
        runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val labelsArr = obj.optJSONArray("toolLabels")
                val labels = if (labelsArr == null) {
                    emptyList()
                } else {
                    buildList(labelsArr.length()) {
                        for (j in 0 until labelsArr.length()) {
                            val label = labelsArr.optString(j, "").trim()
                            if (label.isNotEmpty()) add(label)
                        }
                    }
                }
                WidgetChatMessage(
                    fromUser = obj.optBoolean("fromUser", false),
                    text = obj.optString("text", ""),
                    timestamp = obj.optLong("timestamp", 0L),
                    updatedWidget = obj.optBoolean("updatedWidget", false),
                    toolLabels = labels
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveChat(context: Context, id: String, messages: List<WidgetChatMessage>) {
        synchronized(lock) {
            val dir = widgetDir(context, id).apply { mkdirs() }
            val arr = JSONArray()
            messages.forEach { msg ->
                val labelsArr = JSONArray()
                msg.toolLabels.forEach { labelsArr.put(it) }
                arr.put(
                    JSONObject()
                        .put("fromUser", msg.fromUser)
                        .put("text", msg.text)
                        .put("timestamp", msg.timestamp)
                        .put("updatedWidget", msg.updatedWidget)
                        .put("toolLabels", labelsArr)
                )
            }
            writeAtomic(File(dir, CHAT_FILE), arr.toString())
        }
        bumpVersion()
    }

    fun clearChat(context: Context, id: String) {
        synchronized(lock) {
            File(widgetDir(context, id), CHAT_FILE).delete()
        }
        bumpVersion()
    }

    private fun encodeSpec(spec: TodayWidgetSpec): JSONObject {
        val feedsJson = JSONArray()
        spec.feeds.forEach { feed ->
            feedsJson.put(JSONObject().put("label", feed.label).put("url", feed.url))
        }
        val mcpIdsJson = JSONArray()
        spec.mcpServerIds.forEach { mcpIdsJson.put(it) }
        val mcpCallsJson = JSONArray()
        spec.mcpRefreshCalls.forEach { call ->
            mcpCallsJson.put(
                JSONObject()
                    .put("serverId", call.serverId)
                    .put("toolName", call.toolName)
                    .put("argumentsJson", call.argumentsJson)
            )
        }
        return JSONObject()
            .put("id", spec.id)
            .put("title", spec.title)
            .put("prompt", spec.prompt)
            .put("interaction", spec.interaction.name)
            .put("refresh", spec.refresh.name)
            .put("includeDaymark", spec.includeDaymark)
            .put("includeNotifications", spec.includeNotifications)
            .put("notificationFilter", spec.notificationFilter)
            .put("includeGmail", spec.includeGmail)
            .put("gmailQuery", spec.gmailQuery)
            .put("mcpServerIds", mcpIdsJson)
            .put("mcpRefreshCalls", mcpCallsJson)
            .put("feeds", feedsJson)
            .put("manualContext", spec.manualContext)
            .put("dataSchema", spec.dataSchema)
            .put("lastUpdatedAt", spec.lastUpdatedAt)
            .put("lastUpdatedDay", spec.lastUpdatedDay)
            .put("lastError", spec.lastError ?: JSONObject.NULL)
            .put("pinnedHeightDp", spec.pinnedHeightDp)
            .put("order", spec.order)
            .put("onToday", spec.onToday)
    }

    private fun decodeSpec(raw: String): TodayWidgetSpec? = runCatching {
        val obj = JSONObject(raw)
        val feedsArr = obj.optJSONArray("feeds") ?: JSONArray()
        val feeds = buildList {
            for (i in 0 until feedsArr.length()) {
                val item = feedsArr.optJSONObject(i) ?: continue
                val url = item.optString("url", "").trim()
                if (url.isNotEmpty()) {
                    add(WidgetFeedSource(item.optString("label", ""), url))
                }
            }
        }
        val mcpIdsArr = obj.optJSONArray("mcpServerIds") ?: JSONArray()
        val mcpServerIds = buildList {
            for (i in 0 until mcpIdsArr.length()) {
                val sid = mcpIdsArr.optString(i, "").trim()
                if (sid.isNotEmpty()) add(sid)
            }
        }
        val mcpCallsArr = obj.optJSONArray("mcpRefreshCalls") ?: JSONArray()
        val mcpRefreshCalls = buildList {
            for (i in 0 until mcpCallsArr.length()) {
                val item = mcpCallsArr.optJSONObject(i) ?: continue
                val sid = item.optString("serverId", "").trim()
                val tool = item.optString("toolName", "").trim()
                if (sid.isNotEmpty() && tool.isNotEmpty()) {
                    add(
                        McpRefreshCall(
                            serverId = sid,
                            toolName = tool,
                            argumentsJson = item.optString("argumentsJson", "{}").ifBlank { "{}" }
                        )
                    )
                }
            }
        }
        val interaction = WidgetInteraction.entries.firstOrNull {
            it.name == obj.optString("interaction")
        } ?: WidgetInteraction.TALKABLE
        val refresh = WidgetRefresh.entries.firstOrNull {
            it.name == obj.optString("refresh")
        } ?: WidgetRefresh.DAILY
        val err = if (obj.isNull("lastError")) null else obj.optString("lastError", "").ifBlank { null }
        TodayWidgetSpec(
            id = obj.getString("id"),
            title = obj.optString("title", "Widget"),
            prompt = obj.optString("prompt", ""),
            interaction = interaction,
            refresh = refresh,
            includeDaymark = obj.optBoolean("includeDaymark", false),
            includeNotifications = obj.optBoolean("includeNotifications", false),
            notificationFilter = obj.optString("notificationFilter", "mail"),
            includeGmail = obj.optBoolean("includeGmail", false),
            gmailQuery = obj.optString("gmailQuery", "newer_than:1d").ifBlank { "newer_than:1d" },
            mcpServerIds = mcpServerIds,
            mcpRefreshCalls = mcpRefreshCalls,
            feeds = feeds,
            manualContext = obj.optString("manualContext", ""),
            dataSchema = obj.optString("dataSchema", ""),
            lastUpdatedAt = obj.optLong("lastUpdatedAt", 0L),
            lastUpdatedDay = obj.optLong("lastUpdatedDay", -1L),
            lastError = err,
            pinnedHeightDp = obj.optInt("pinnedHeightDp", 180).coerceIn(64, 960),
            order = obj.optInt("order", 0),
            onToday = obj.optBoolean("onToday", true)
        )
    }.getOrNull()
}

/**
 * Prompt templates, Daymark theme CSS generation, safe HTML shell assembly, and pure response parsers
 * for Daymark's embedded Today AI widgets.
 */
internal object TodayWidgetSkill {

    private fun Color.toCssHex(): String {
        val argb = toArgb()
        return String.format(Locale.US, "#%06X", argb and 0xFFFFFF)
    }

    private fun Color.toCssRgba(alphaOverride: Float? = null): String {
        val argb = toArgb()
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        val a = alphaOverride ?: (((argb ushr 24) and 0xFF) / 255f)
        return String.format(Locale.US, "rgba(%d, %d, %d, %.3f)", r, g, b, a)
    }

    /** Generates CSS custom properties and base reset matching Daymark's Zen (dark) / Sorbet (light) palette. */
    fun themeCss(light: Boolean, accent: Accent): String {
        val vars = if (light) {
            """
            :root {
              color-scheme: light;
              --bg: transparent;
              --surface: rgba(42, 31, 26, 0.04);
              --surface-raised: #F1F1F1;
              --border: rgba(42, 31, 26, 0.10);
              --text: #221A16;
              --muted: #75685F;
              --accent: ${accent.fill.toCssHex()};
              --accent-ink: ${accent.ink.toCssHex()};
              --accent-soft: ${accent.container.toCssHex()};
              --on-accent: ${accent.onFill.toCssHex()};
              --amber: #E07B00;
              --danger: #E5303A;
            }
            """.trimIndent()
        } else {
            """
            :root {
              color-scheme: dark;
              --bg: transparent;
              --surface: rgba(255, 255, 255, 0.07);
              --surface-raised: rgba(255, 255, 255, 0.13);
              --border: rgba(255, 255, 255, 0.12);
              --text: #EDEAE3;
              --muted: #A39F96;
              --accent: #7FA595;
              --accent-ink: #B4CDBF;
              --accent-soft: ${Color(0x4D9DBBAB).toCssRgba()};
              --on-accent: #14201A;
              --amber: #D9BC8C;
              --danger: #DE8E80;
            }
            """.trimIndent()
        }
        return """
            $vars
            *, *::before, *::after { box-sizing: border-box; }
            html, body {
              margin: 0;
              padding: 0;
              background: var(--bg);
              color: var(--text);
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
              font-size: 14px;
              line-height: 1.45;
              overflow-x: hidden;
              -webkit-tap-highlight-color: transparent;
            }
            a { color: var(--accent-ink); text-decoration: none; }
        """.trimIndent()
    }

    /** Polished fallback template used if a model omits or breaks `<template>`. */
    val FALLBACK_TEMPLATE: String = """
        <style>
          .dw-wrap { display: flex; flex-direction: column; gap: 10px; padding: 2px 0; }
          .dw-head { display: flex; flex-direction: column; gap: 4px; }
          .dw-headline { font-size: 15px; font-weight: 600; color: var(--text); }
          .dw-summary { font-size: 13px; color: var(--muted); line-height: 1.45; }
          .dw-stats { display: flex; flex-wrap: wrap; gap: 8px; }
          .dw-stat {
            flex: 1 1 88px;
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 12px;
            padding: 8px 10px;
          }
          .dw-stat-val { font-size: 16px; font-weight: 700; color: var(--accent-ink); }
          .dw-stat-lbl { font-size: 11px; color: var(--muted); margin-top: 1px; }
          .dw-section { display: flex; flex-direction: column; gap: 6px; }
          .dw-sec-title {
            font-size: 11px;
            font-weight: 600;
            letter-spacing: 0.08em;
            text-transform: uppercase;
            color: var(--muted);
            padding-top: 2px;
          }
          .dw-item {
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 12px;
            padding: 9px 11px;
            display: flex;
            flex-direction: column;
            gap: 4px;
          }
          .dw-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
          .dw-item-title { font-size: 13.5px; font-weight: 600; color: var(--text); }
          .dw-item-meta { font-size: 11.5px; color: var(--muted); }
          .dw-badge {
            font-size: 10.5px;
            font-weight: 600;
            padding: 2px 7px;
            border-radius: 999px;
            background: var(--accent-soft);
            color: var(--accent-ink);
            white-space: nowrap;
          }
          .dw-chips { display: flex; flex-wrap: wrap; gap: 6px; padding-top: 2px; }
          .dw-chip {
            border: 1px solid var(--border);
            background: var(--surface-raised);
            color: var(--text);
            font-size: 12px;
            font-weight: 500;
            border-radius: 999px;
            padding: 5px 11px;
            cursor: pointer;
          }
          .dw-empty { font-size: 13px; color: var(--muted); padding: 6px 0; }
        </style>
        <div id="dw-root" class="dw-wrap"></div>
        <script>
          window.renderWidget = function(data) {
            var root = document.getElementById('dw-root');
            if (!root) return;
            root.innerHTML = '';
            data = data || {};
            function el(tag, cls, text) {
              var node = document.createElement(tag);
              if (cls) node.className = cls;
              if (text !== undefined && text !== null) node.textContent = String(text);
              return node;
            }
            var headline = data.headline || data.title || '';
            var summary = data.summary || data.subtitle || '';
            if (headline || summary) {
              var head = el('div', 'dw-head');
              if (headline) head.appendChild(el('div', 'dw-headline', headline));
              if (summary) head.appendChild(el('div', 'dw-summary', summary));
              root.appendChild(head);
            }
            if (Array.isArray(data.stats) && data.stats.length) {
              var statsRow = el('div', 'dw-stats');
              data.stats.forEach(function(st) {
                var card = el('div', 'dw-stat');
                card.appendChild(el('div', 'dw-stat-val', st.value !== undefined ? st.value : '—'));
                card.appendChild(el('div', 'dw-stat-lbl', st.label || ''));
                statsRow.appendChild(card);
              });
              root.appendChild(statsRow);
            }
            function renderItems(items, container) {
              items.forEach(function(item) {
                if (typeof item === 'string') {
                  container.appendChild(el('div', 'dw-item', item));
                  return;
                }
                var card = el('div', 'dw-item');
                var top = el('div', 'dw-row');
                var titleText = item.title || item.name || item.subject || item.label || '';
                if (item.url) {
                  var a = el('a', 'dw-item-title', titleText || item.url);
                  a.href = item.url;
                  top.appendChild(a);
                } else {
                  top.appendChild(el('div', 'dw-item-title', titleText));
                }
                var badge = item.badge || item.tag || item.priority || item.status || '';
                if (badge) top.appendChild(el('span', 'dw-badge', badge));
                card.appendChild(top);
                var sub = item.summary || item.detail || item.details || item.snippet || '';
                if (sub) card.appendChild(el('div', 'dw-summary', sub));
                var meta = item.meta || item.time || item.sender || item.source || '';
                if (meta) card.appendChild(el('div', 'dw-item-meta', meta));
                if (window.__WIDGET_TALKABLE__ && item.askPrompt) {
                  var chips = el('div', 'dw-chips');
                  var btn = el('button', 'dw-chip', item.askLabel || 'Ask about this');
                  btn.type = 'button';
                  btn.onclick = function() { window.askWidget(item.askPrompt); };
                  chips.appendChild(btn);
                  card.appendChild(chips);
                }
                container.appendChild(card);
              });
            }
            var groups = data.sections || data.groups;
            if (Array.isArray(groups) && groups.length) {
              groups.forEach(function(sec) {
                var box = el('div', 'dw-section');
                if (sec.title || sec.name) box.appendChild(el('div', 'dw-sec-title', sec.title || sec.name));
                if (Array.isArray(sec.items)) renderItems(sec.items, box);
                root.appendChild(box);
              });
            }
            if (Array.isArray(data.items) && data.items.length) {
              var box = el('div', 'dw-section');
              renderItems(data.items, box);
              root.appendChild(box);
            }
            var prompts = data.actions || data.chips || data.prompts;
            if (window.__WIDGET_TALKABLE__ && Array.isArray(prompts) && prompts.length) {
              var bar = el('div', 'dw-chips');
              prompts.forEach(function(p) {
                var label = typeof p === 'string' ? p : (p.label || p.title || p.prompt || '');
                var promptText = typeof p === 'string' ? p : (p.prompt || p.label || '');
                if (!label) return;
                var btn = el('button', 'dw-chip', label);
                btn.type = 'button';
                btn.onclick = function() { window.askWidget(promptText); };
                bar.appendChild(btn);
              });
              root.appendChild(bar);
            }
            if (!root.childElementCount) {
              root.appendChild(el('div', 'dw-empty', 'Nothing to show yet.'));
            }
            if (window.__reportHeight) window.__reportHeight();
          };
        </script>
    """.trimIndent()

    /**
     * Wraps [templateHtml] and [dataJson] into a self-contained HTML5 document with Daymark CSS variables,
     * dynamic height reporting, live theme switching, and talkable bridge wiring.
     */
    fun buildPreviewHtml(
        templateHtml: String,
        dataJson: String,
        themeCss: String,
        talkable: Boolean
    ): String {
        val validJson = extractJsonObject(dataJson) ?: "{}"
        // Escape sequences that could close <script> early or break JS string/line literals.
        val safeData = validJson
            .replace("</", "<\\/")
            .replace("<!--", "<\\!--")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        val bodySnippet = unwrapTemplateSnippet(templateHtml)

        return """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
              <style id="daymark-theme">$themeCss</style>
              <script>
                window.__WIDGET_TALKABLE__ = $talkable;
                window.__WIDGET_DATA__ = $safeData;
                window.askWidget = function(prompt) {
                  if (!window.__WIDGET_TALKABLE__) return;
                  if (window.DaymarkWidget && typeof window.DaymarkWidget.onAsk === 'function') {
                    window.DaymarkWidget.onAsk(String(prompt || ''));
                  }
                };
                window.__reportHeight = function() {
                  if (window.__heightRaf) cancelAnimationFrame(window.__heightRaf);
                  window.__heightRaf = requestAnimationFrame(function() {
                    var bodyH = document.body ? document.body.scrollHeight : 0;
                    var docH = document.documentElement ? document.documentElement.scrollHeight : 0;
                    var h = Math.max(bodyH, docH);
                    if (h > 0 && window.DaymarkWidget && typeof window.DaymarkWidget.onHeight === 'function') {
                      window.DaymarkWidget.onHeight(Math.ceil(h));
                    }
                  });
                };
                window.applyDaymarkTheme = function(cssText) {
                  var el = document.getElementById('daymark-theme');
                  if (el) el.textContent = cssText;
                  if (window.__reportHeight) window.__reportHeight();
                };
              </script>
            </head>
            <body>
              $bodySnippet
              <script>
                (function() {
                  function boot() {
                    try {
                      if (typeof window.renderWidget === 'function') {
                        window.renderWidget(window.__WIDGET_DATA__);
                      } else {
                        document.body.innerHTML = '<div style="color:var(--muted);font-size:13px;">Widget renderer missing. Tap refresh to rebuild.</div>';
                      }
                    } catch (err) {
                      var msg = (err && err.message) ? err.message : 'Could not render widget.';
                      var box = document.createElement('div');
                      box.style.cssText = 'color:var(--danger);font-size:12px;padding:6px 0;';
                      box.textContent = 'Render error: ' + msg;
                      document.body.appendChild(box);
                    }
                    if (window.ResizeObserver && document.body) {
                      new ResizeObserver(function() { window.__reportHeight(); }).observe(document.body);
                    }
                    if (window.MutationObserver && document.body) {
                      new MutationObserver(function() { window.__reportHeight(); }).observe(document.body, {
                        childList: true, subtree: true, attributes: true, characterData: true
                      });
                    }
                    document.addEventListener('toggle', function() { window.__reportHeight(); }, true);
                    window.__reportHeight();
                  }
                  if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', boot);
                  } else {
                    boot();
                  }
                  window.addEventListener('load', function() { window.__reportHeight(); });
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun unwrapTemplateSnippet(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.contains("<body", ignoreCase = true)) return trimmed
        val styleBlocks = Regex("(?is)<style\\b[^>]*>.*?</style>").findAll(trimmed).map { it.value }.joinToString("\n")
        val bodyInner = Regex("(?is)<body\\b[^>]*>(.*?)</body>").find(trimmed)?.groupValues?.get(1) ?: trimmed
        return listOf(styleBlocks, bodyInner).filter { it.isNotBlank() }.joinToString("\n")
    }

    /** System prompt teaching the model Daymark's mobile widget UI artifact skill. */
    fun templateSystemPrompt(spec: TodayWidgetSpec): String {
        val interactiveRule = if (spec.interaction == WidgetInteraction.TALKABLE) {
            "- This widget is TALKABLE. Include compact interactive prompt chips or item action buttons where genuinely helpful, calling `window.askWidget('clear question or action')` on click."
        } else {
            "- This widget is STATIC. Do not render chat buttons or call `window.askWidget`."
        }
        return """
            You design and build bespoke, calm, mobile-first HTML/CSS/JS widgets embedded inside Daymark's Today screen.

            Widget title: ${spec.title}
            Widget goal: ${spec.prompt}

            Design & runtime rules:
            - Output an embeddable HTML snippet (CSS `<style>`, root `<div id="app"></div>`, and `<script>`) — NOT a full `<html>/<body>` wrapper.
            - Use ONLY the provided Daymark CSS variables so light and dark themes switch seamlessly:
              `--bg` (transparent), `--surface`, `--surface-raised`, `--border`, `--text`, `--muted`, `--accent`, `--accent-ink`, `--accent-soft`, `--on-accent`, `--amber`, `--danger`.
            - Keep `background: transparent` on the root container; the widget already sits inside a rounded Daymark card.
            - No external CDNs, no external fonts, no `<script src=...>`, no `fetch` or `XMLHttpRequest`, no `localStorage`, no `alert()`.
            - Mobile-first layout: zero horizontal overflow, clean spacing (`8px`-`12px` gaps), rounded `12px`-`14px` inner subcards, crisp badges, stat pills, progress bars, inline SVGs, or `<details>/<summary>` accordions when helpful.
            - Define `window.renderWidget = function(data) { ... }` that idempotently clears and renders `#app` from `data`, safely escaping or using `textContent` (never trust raw source HTML). Call `if (window.__reportHeight) window.__reportHeight();` after rendering and on any interactive toggle.
            $interactiveRule
            - Ground `<data>` strictly in the provided source context. Never invent emails, notifications, tasks, events, or feed articles. If data is empty or sparse, show a calm empty state.

            Return EXACTLY these three tagged blocks in order and nothing else outside them:
            <schema>
            Concise JSON schema description of the `data` object expected by `window.renderWidget(data)`.
            </schema>
            <template>
            Self-contained `<style>...</style><div id="app"></div><script>...</script>` snippet.
            </template>
            <data>
            Valid JSON object matching `<schema>` populated strictly from the provided context.
            </data>
        """.trimIndent()
    }

    /** Fast data-only refresh prompt preserving the existing widget template & schema. */
    fun dataUpdateSystemPrompt(spec: TodayWidgetSpec): String = """
        You refresh the JSON data for an existing Daymark Today widget titled "${spec.title}".
        Widget goal: ${spec.prompt}

        Expected JSON schema:
        ${spec.dataSchema.ifBlank { "A JSON object with headline, summary, optional stats array [{label, value}], and sections/items arrays matching the widget goal." }}

        Rules:
        - Strictly ground every field in the provided source context. NEVER invent emails, notifications, tasks, events, numbers, or links.
        - If a source has no items or is empty, reflect that honestly in the JSON (empty arrays and a calm summary).
        - Reply with ONLY a valid JSON object matching the schema (no markdown explanation, no HTML).
    """.trimIndent()

    /** System prompt for conversational follow-ups on a talkable widget. */
    fun chatSystemPrompt(
        spec: TodayWidgetSpec,
        currentDataJson: String,
        sourceContext: String
    ): String = """
        You are the assistant for Daymark's Today widget "${spec.title}".
        Widget goal: ${spec.prompt}

        Current widget data (JSON):
        ${currentDataJson.ifBlank { "{}" }}

        Widget data schema:
        ${spec.dataSchema.ifBlank { "JSON object matching the current widget data structure." }}

        Latest source context:
        ${sourceContext.ifBlank { "(No external source context configured.)" }}

        Rules:
        - Answer calmly, concisely, and directly in plain text or short `- ` bullets. Never invent facts beyond the current widget data and source context.
        - If the user asks to update, filter, reorganize, add to, or edit what the widget shows (or pastes new information to incorporate), ALSO append an updated complete JSON object at the very end of your reply inside:
          <widget_data>{...}</widget_data>
        - Only include `<widget_data>` when the widget's displayed data should change, and ensure the JSON matches the widget's schema cleanly.
    """.trimIndent()

    /**
     * Extracts the trimmed inner content of `<tag>...</tag>` (case-insensitive), falling back to an
     * unclosed `<tag ...>...` up to the next `<schema`, `<template`, `<data`, or end-of-string.
     */
    internal fun extractTag(text: String, tag: String): String? {
        val escaped = Regex.escape(tag)
        val closed = Regex("(?is)<$escaped\\b[^>]*>(.*?)</$escaped>")
        closed.find(text)?.groupValues?.get(1)?.trim()?.let { return it }
        val unclosed = Regex("(?is)<$escaped\\b[^>]*>(.*?)(?=<(?:schema|template|data)\\b|\\z)")
        return unclosed.find(text)?.groupValues?.get(1)?.trim()
    }

    /**
     * Extracts and validates a JSON object from [text], handling surrounding prose, markdown code fences,
     * and minor LLM JSON syntax slips (`//` line comments and trailing commas).
     * Uses pure-Kotlin JSON validation so both Android runtime and JVM unit tests validate syntax accurately.
     */
    internal fun extractJsonObject(text: String): String? {
        val stripped = stripLineCommentsOutsideStrings(stripCodeFences(text)).trim()
        if (stripped.startsWith("{") && stripped.endsWith("}")) {
            validateJsonObject(stripped)?.let { return it }
        }
        var searchFrom = 0
        while (searchFrom < stripped.length) {
            val start = stripped.indexOf('{', searchFrom)
            if (start < 0) return null
            val end = findBalancedBraceEnd(stripped, start)
            if (end > start) {
                val candidate = stripped.substring(start, end + 1)
                validateJsonObject(candidate)?.let { return it }
            }
            searchFrom = start + 1
        }
        return null
    }

    private fun validateJsonObject(candidate: String): String? {
        val withoutComments = stripLineCommentsOutsideStrings(candidate).trim()
        val sanitized = if (JsonValidator.isValidObject(withoutComments)) {
            withoutComments
        } else {
            withoutComments.replace(Regex(",\\s*([}\\]])"), "$1").trim()
        }
        if (!JsonValidator.isValidObject(sanitized)) return null
        val androidSerialized = runCatching { JSONObject(sanitized).toString() }.getOrNull()
        return androidSerialized?.takeIf { it.isNotBlank() } ?: sanitized
    }

    private fun stripLineCommentsOutsideStrings(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        var inString = false
        var escaped = false
        while (i < raw.length) {
            val ch = raw[i]
            if (inString) {
                out.append(ch)
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                i++
            } else {
                if (ch == '"') {
                    inString = true
                    out.append(ch)
                    i++
                } else if (ch == '/' && i + 1 < raw.length && raw[i + 1] == '/') {
                    i += 2
                    while (i < raw.length && raw[i] != '\n' && raw[i] != '\r') {
                        i++
                    }
                } else {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    private object JsonValidator {
        fun isValidObject(src: String): Boolean {
            val p = Parser(src)
            p.skipWs()
            if (!p.parseObject()) return false
            p.skipWs()
            return p.pos == src.length
        }

        private class Parser(private val s: String) {
            var pos = 0

            fun skipWs() {
                while (pos < s.length && s[pos].isWhitespace()) pos++
            }

            fun parseValue(): Boolean {
                skipWs()
                if (pos >= s.length) return false
                return when (s[pos]) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> matchLiteral("true")
                    'f' -> matchLiteral("false")
                    'n' -> matchLiteral("null")
                    '-', in '0'..'9' -> parseNumber()
                    else -> false
                }
            }

            fun parseObject(): Boolean {
                if (pos >= s.length || s[pos] != '{') return false
                pos++
                skipWs()
                if (pos < s.length && s[pos] == '}') { pos++; return true }
                while (true) {
                    skipWs()
                    if (!parseString()) return false
                    skipWs()
                    if (pos >= s.length || s[pos] != ':') return false
                    pos++
                    if (!parseValue()) return false
                    skipWs()
                    if (pos >= s.length) return false
                    when (s[pos]) {
                        ',' -> pos++
                        '}' -> { pos++; return true }
                        else -> return false
                    }
                }
            }

            private fun parseArray(): Boolean {
                if (pos >= s.length || s[pos] != '[') return false
                pos++
                skipWs()
                if (pos < s.length && s[pos] == ']') { pos++; return true }
                while (true) {
                    if (!parseValue()) return false
                    skipWs()
                    if (pos >= s.length) return false
                    when (s[pos]) {
                        ',' -> pos++
                        ']' -> { pos++; return true }
                        else -> return false
                    }
                }
            }

            private fun parseString(): Boolean {
                if (pos >= s.length || s[pos] != '"') return false
                pos++
                while (pos < s.length) {
                    val ch = s[pos++]
                    if (ch == '"') return true
                    if (ch == '\\') {
                        if (pos >= s.length) return false
                        val esc = s[pos++]
                        if (esc == 'u') {
                            if (pos + 4 > s.length) return false
                            for (i in 0 until 4) {
                                val h = s[pos++]
                                val hex = h in '0'..'9' || h in 'a'..'f' || h in 'A'..'F'
                                if (!hex) return false
                            }
                        } else if (esc !in "\"\\/bfnrt") return false
                    } else if (ch.code < 0x20) return false
                }
                return false
            }

            private fun parseNumber(): Boolean {
                val start = pos
                if (pos < s.length && s[pos] == '-') pos++
                if (pos >= s.length || s[pos] !in '0'..'9') return false
                if (s[pos] == '0') pos++ else while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos < s.length && s[pos] == '.') {
                    pos++
                    if (pos >= s.length || s[pos] !in '0'..'9') return false
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                    pos++
                    if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                    if (pos >= s.length || s[pos] !in '0'..'9') return false
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                return pos > start
            }

            private fun matchLiteral(lit: String): Boolean {
                if (!s.startsWith(lit, pos)) return false
                pos += lit.length
                return true
            }
        }
    }

    private fun findBalancedBraceEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun stripCodeFences(raw: String): String {
        val trimmed = raw.trim()
        val fenced = Regex("(?is)^```[a-zA-Z0-9_-]*\\s*\\n?(.*?)\\n?```$").find(trimmed)
        return (fenced?.groupValues?.get(1) ?: trimmed).trim()
    }

    /** Parses `<schema>`, `<template>`, and `<data>` from a template build reply. */
    internal fun parseTemplateBuild(reply: String): Triple<String?, String?, String?> {
        val schema = extractTag(reply, "schema")?.takeIf { it.isNotBlank() }
        val template = extractTag(reply, "template")
            ?.let(::stripCodeFences)
            ?.takeIf { it.isNotBlank() }
        val dataRaw = extractTag(reply, "data")
        val fallbackText = Regex("(?is)<(schema|template)\\b[^>]*>.*?</\\1>").replace(reply, "")
        val data = dataRaw?.let(::extractJsonObject) ?: extractJsonObject(fallbackText)
        return Triple(schema, template, data)
    }

    /**
     * Splits a talkable widget chat reply into `(cleanVisibleReply, updatedDataJsonOrNull)` by extracting
     * and stripping any trailing or inline `<widget_data>{...}</widget_data>` block.
     */
    internal fun extractChatDataUpdate(reply: String): Pair<String, String?> {
        val tagPattern = Regex("(?is)<widget_data\\b[^>]*>(.*?)</widget_data>")
        val match = tagPattern.find(reply) ?: return reply.trim() to null
        val json = extractJsonObject(match.groupValues[1])
        val visible = tagPattern.replace(reply, "").trim()
        return visible to json
    }
}

/**
 * Executes AI build, refresh, and redesign workflows for Today AI widgets and persists results
 * via [TodayWidgetStore].
 */
internal object TodayWidgetRunner {

    /** Builds (or rebuilds) a widget's schema, HTML template, and initial data JSON from [sourceText]. */
    suspend fun buildWidget(
        context: Context,
        spec: TodayWidgetSpec,
        sourceText: String,
        light: Boolean,
        accent: Accent,
        onStatus: (AiStatus) -> Unit = {},
        onProgress: (String) -> Unit = {}
    ): TodayWidgetSpec {
        onProgress("Designing widget…")
        val userTurn = buildString {
            appendLine("Build the widget \"${spec.title}\".")
            if (spec.prompt.isNotBlank()) appendLine("Goal: ${spec.prompt}")
            appendLine("\nSource context:")
            appendLine(sourceText.ifBlank { "(No external source context provided.)" })
        }
        return try {
            var stage = 0
            val streamBuf = StringBuilder()
            val reply = Ai.stream(
                context = context,
                system = TodayWidgetSkill.templateSystemPrompt(spec),
                turns = listOf(AiTurn(true, userTurn)),
                maxTokens = 4000,
                effort = AiEffort.MEDIUM,
                onStatus = onStatus
            ) { chunk ->
                val text = synchronized(streamBuf) {
                    streamBuf.append(chunk)
                    streamBuf.toString()
                }
                if (stage < 1 && text.contains("<template", ignoreCase = true)) {
                    stage = 1
                    onProgress("Writing layout…")
                }
                if (stage < 2 && text.contains("<data", ignoreCase = true)) {
                    stage = 2
                    onProgress("Populating data…")
                }
            }
            val (parsedSchema, parsedTemplate, parsedData) = TodayWidgetSkill.parseTemplateBuild(reply)
            val schema = parsedSchema ?: spec.dataSchema
            var dataJson = parsedData
            if (dataJson == null) {
                onProgress("Formatting data…")
                val specForFollowUp = if (schema != spec.dataSchema) spec.copy(dataSchema = schema) else spec
                val followUpReply = try {
                    Ai.stream(
                        context = context,
                        system = TodayWidgetSkill.dataUpdateSystemPrompt(specForFollowUp),
                        turns = listOf(
                            AiTurn(
                                true,
                                "Source context:\n${sourceText.ifBlank { "(No external source context provided.)" }}\n\nReturn ONLY a valid JSON object matching the widget goal."
                            )
                        ),
                        maxTokens = 1200,
                        effort = AiEffort.LOW,
                        onStatus = onStatus
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                dataJson = followUpReply?.let(TodayWidgetSkill::extractJsonObject)
            }
            if (dataJson == null) {
                val summary = reply.trim().take(240).ifBlank {
                    "Widget ready. Tap refresh or chat to update."
                }
                dataJson = JSONObject()
                    .put("headline", spec.title)
                    .put("summary", summary)
                    .put("items", JSONArray())
                    .toString()
            }
            val templateHtml = parsedTemplate?.takeIf { it.contains("renderWidget") }
                ?: TodayWidgetSkill.FALLBACK_TEMPLATE

            val updated = spec.copy(
                dataSchema = schema,
                lastUpdatedAt = System.currentTimeMillis(),
                lastUpdatedDay = LocalDate.now().toEpochDay(),
                lastError = null
            )
            TodayWidgetStore.upsert(context, updated)
            TodayWidgetStore.saveTemplate(context, updated.id, templateHtml, schema)
            TodayWidgetStore.saveDataAndPreview(context, updated.id, dataJson, light, accent)
            updated
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failed = spec.copy(lastError = t.message ?: "Couldn't build widget.")
            TodayWidgetStore.upsert(context, failed)
            failed
        }
    }

    /** Refreshes a widget's JSON data against [sourceText], building the template first if missing. */
    suspend fun refreshWidgetData(
        context: Context,
        spec: TodayWidgetSpec,
        sourceText: String,
        light: Boolean,
        accent: Accent,
        onStatus: (AiStatus) -> Unit = {}
    ): TodayWidgetSpec {
        if (TodayWidgetStore.readTemplate(context, spec.id) == null) {
            return buildWidget(context, spec, sourceText, light, accent, onStatus = onStatus)
        }
        val userTurn = buildString {
            appendLine("Refresh the widget data for \"${spec.title}\".")
            appendLine("Source context:")
            appendLine(sourceText.ifBlank { "(No external source context provided.)" })
        }
        return try {
            val reply = Ai.stream(
                context = context,
                system = TodayWidgetSkill.dataUpdateSystemPrompt(spec),
                turns = listOf(AiTurn(true, userTurn)),
                maxTokens = 2000,
                effort = AiEffort.LOW,
                onStatus = onStatus
            )
            val dataJson = TodayWidgetSkill.extractJsonObject(reply)
                ?: throw AiException("Couldn't parse updated widget data.")
            val updated = spec.copy(
                lastUpdatedAt = System.currentTimeMillis(),
                lastUpdatedDay = LocalDate.now().toEpochDay(),
                lastError = null
            )
            TodayWidgetStore.upsert(context, updated)
            TodayWidgetStore.saveDataAndPreview(context, updated.id, dataJson, light, accent)
            updated
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failed = spec.copy(lastError = t.message ?: "Couldn't refresh widget.")
            TodayWidgetStore.upsert(context, failed)
            failed
        }
    }

    /** Redesigns a widget's HTML template following [instruction] while keeping its data grounded in [sourceText]. */
    suspend fun redesignTemplate(
        context: Context,
        spec: TodayWidgetSpec,
        instruction: String,
        sourceText: String,
        light: Boolean,
        accent: Accent,
        onStatus: (AiStatus) -> Unit = {}
    ): TodayWidgetSpec {
        val currentTemplate = TodayWidgetStore.readTemplate(context, spec.id)
        val currentData = TodayWidgetStore.readData(context, spec.id)
        val userTurn = buildString {
            appendLine("Redesign the widget \"${spec.title}\" according to this request:")
            appendLine(instruction.trim())
            if (!currentTemplate.isNullOrBlank()) {
                appendLine("\nCurrent template:")
                appendLine(currentTemplate)
            }
            if (!currentData.isNullOrBlank()) {
                appendLine("\nCurrent data:")
                appendLine(currentData)
            }
            appendLine("\nLatest source context:")
            appendLine(sourceText.ifBlank { "(No external source context provided.)" })
        }
        return try {
            val reply = Ai.stream(
                context = context,
                system = TodayWidgetSkill.templateSystemPrompt(spec),
                turns = listOf(AiTurn(true, userTurn)),
                maxTokens = 4000,
                effort = AiEffort.MEDIUM,
                onStatus = onStatus
            )
            val (parsedSchema, parsedTemplate, parsedData) = TodayWidgetSkill.parseTemplateBuild(reply)
            val templateHtml = parsedTemplate?.takeIf { it.contains("renderWidget") }
                ?: throw AiException("Couldn't generate redesigned layout.")
            val dataJson = parsedData ?: currentData
                ?: throw AiException("Redesigned reply didn't include widget data.")
            val schema = parsedSchema ?: spec.dataSchema

            val updated = spec.copy(
                dataSchema = schema,
                lastUpdatedAt = System.currentTimeMillis(),
                lastUpdatedDay = LocalDate.now().toEpochDay(),
                lastError = null
            )
            TodayWidgetStore.upsert(context, updated)
            TodayWidgetStore.saveTemplate(context, updated.id, templateHtml, schema)
            TodayWidgetStore.saveDataAndPreview(context, updated.id, dataJson, light, accent)
            updated
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failed = spec.copy(lastError = t.message ?: "Couldn't redesign widget.")
            TodayWidgetStore.upsert(context, failed)
            failed
        }
    }
}
