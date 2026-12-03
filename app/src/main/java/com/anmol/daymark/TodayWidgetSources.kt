package com.anmol.daymark

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.Charset
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/** A notification captured from the device status bar for Today widget summaries. */
internal data class CapturedNotification(
    val id: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val timestamp: Long
)

/** A user-configured RSS, Atom, JSON, or web page source for a Today widget. */
internal data class WidgetFeedSource(
    val label: String,
    val url: String
)

/** A single parsed entry from an RSS or Atom feed. */
internal data class FeedItem(
    val title: String,
    val summary: String,
    val published: String,
    val link: String
)

/**
 * Listens for posted system notifications and offloads persistence so the Binder thread never blocks.
 */
class WidgetNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.isOngoing) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val appCtx = applicationContext ?: this
        val pkg = sbn.packageName?.takeIf { it.isNotBlank() } ?: return
        if (pkg == appCtx.packageName) return

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val baseText = bigText.ifEmpty {
            extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        }
        val linesText = extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
            ?.joinToString("\n")
            .orEmpty()

        // Inbox-style notifications (such as Gmail) put individual message lines in EXTRA_TEXT_LINES.
        val text = if (linesText.isNotEmpty() && linesText != baseText && linesText.length > baseText.length) {
            linesText
        } else {
            baseText
        }

        if (title.isBlank() && text.isBlank()) return

        val appLabel = resolveAppLabel(pkg)
        val entry = CapturedNotification(
            id = UUID.randomUUID().toString(),
            packageName = pkg,
            appLabel = appLabel,
            title = title,
            text = text,
            timestamp = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        )

        ioExecutor.execute {
            runCatching { WidgetNotifications.record(appCtx, entry) }
        }
    }

    private fun resolveAppLabel(packageName: String): String {
        labelCache[packageName]?.let { return it }
        val resolved = runCatching {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString().trim()
        }.getOrDefault("").ifBlank { packageName }
        labelCache.putIfAbsent(packageName, resolved)
        return labelCache[packageName] ?: resolved
    }

    companion object {
        private val ioExecutor = Executors.newSingleThreadExecutor()
        private val labelCache = ConcurrentHashMap<String, String>()
    }
}

/**
 * Thread-safe local store and formatter for captured notifications used by Today AI widgets.
 */
internal object WidgetNotifications {
    private const val DIR_NAME = "today-widgets"
    private const val FILE_NAME = "notifications.json"
    private const val DEDUP_WINDOW_MS = 60_000L
    private const val RETENTION_MS = 48L * 3_600_000L
    private const val MAX_ENTRIES = 200
    private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

    val MAIL_PACKAGES: Set<String> = setOf(
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.fsck.k9",
        "net.thunderbird.android",
        "ch.protonmail.android",
        "com.yahoo.mobile.client.android.mail",
        "com.samsung.android.email.provider",
        "com.readdle.spark",
        "com.fastmail.app",
        "me.bluemail.mail",
        "com.apple.android.mail",
        "ru.mail.mailapp",
        "com.zoho.mail"
    )

    val MESSAGE_PACKAGES: Set<String> = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thoughtcrime.securesms",
        "com.google.android.apps.messaging",
        "com.Slack",
        "com.discord",
        "com.microsoft.teams",
        "com.facebook.orca"
    )

    /** Records a notification after deduplicating recent repeats, pruning >48h items, and capping at 200. */
    @Synchronized
    fun record(context: Context, entry: CapturedNotification) {
        val existing = readAllLocked(context)
        val duplicate = existing.any {
            it.packageName == entry.packageName &&
                it.title == entry.title &&
                it.text == entry.text &&
                abs(entry.timestamp - it.timestamp) <= DEDUP_WINDOW_MS
        }
        if (duplicate) return

        val cutoff = System.currentTimeMillis() - RETENTION_MS
        val updated = (existing + entry)
            .filter { it.timestamp >= cutoff }
            .sortedByDescending { it.timestamp }
            .take(MAX_ENTRIES)
        writeAllLocked(context, updated)
    }

    /** Returns true when Daymark is listed in Android's enabled notification listeners setting. */
    fun isEnabled(context: Context): Boolean = runCatching {
        Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            ?.contains(context.packageName) == true
    }.getOrDefault(false)

    /** Opens Android's Notification Access settings screen so the user can grant listener permission. */
    fun openSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    /** Matches a captured notification against `"all"`, `"mail"`, `"messages"`, or comma-separated app filters. */
    fun matchesFilter(entry: CapturedNotification, filter: String): Boolean {
        val trimmed = filter.trim()
        if (trimmed.isEmpty() || trimmed.equals("all", ignoreCase = true)) return true
        if (trimmed.equals("mail", ignoreCase = true)) {
            return entry.packageName in MAIL_PACKAGES ||
                entry.packageName.contains("mail", ignoreCase = true) ||
                entry.appLabel.contains("mail", ignoreCase = true) ||
                entry.packageName.contains("inbox", ignoreCase = true)
        }
        if (trimmed.equals("messages", ignoreCase = true)) {
            return entry.packageName in MESSAGE_PACKAGES ||
                entry.appLabel.contains("messag", ignoreCase = true)
        }
        val tokens = trimmed.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        return tokens.any { token ->
            entry.packageName.contains(token, ignoreCase = true) ||
                entry.appLabel.contains(token, ignoreCase = true)
        }
    }

    /** Returns captured notifications from the last [hoursBack] hours matching [filter], newest first. */
    @Synchronized
    fun recent(context: Context, filter: String = "all", hoursBack: Int = 24): List<CapturedNotification> {
        val cutoff = System.currentTimeMillis() - hoursBack.toLong().coerceAtLeast(0L) * 3_600_000L
        return readAllLocked(context)
            .filter { it.timestamp >= cutoff && matchesFilter(it, filter) }
            .sortedByDescending { it.timestamp }
    }

    /** Deletes all stored notifications from local storage. */
    @Synchronized
    fun clear(context: Context) {
        storageFile(context).delete()
    }

    /** Formats captured notifications into compact `[HH:mm · AppLabel] Title: Body` lines capped at [maxChars]. */
    fun formatForAi(items: List<CapturedNotification>, maxChars: Int = 8000): String {
        if (items.isEmpty() || maxChars <= 0) return ""
        val zone = ZoneId.systemDefault()
        val out = StringBuilder()

        for (item in items) {
            val time = Instant.ofEpochMilli(item.timestamp).atZone(zone).toLocalTime().format(TIME_FORMATTER)
            val app = item.appLabel.trim().ifBlank { item.packageName.trim() }
            val header = if (app.isNotEmpty()) "[$time · $app]" else "[$time]"

            val title = item.title.trim()
            val body = item.text.trim().replace(Regex("\\s*\n\\s*"), " / ")
            val detail = when {
                title.isNotEmpty() && body.isNotEmpty() -> "$title: $body"
                title.isNotEmpty() -> title
                body.isNotEmpty() -> body
                else -> ""
            }
            val line = if (detail.isNotEmpty()) "$header $detail" else header

            if (out.isEmpty()) {
                if (line.length <= maxChars) {
                    out.append(line)
                } else {
                    out.append(truncateCleanly(line, maxChars))
                    break
                }
            } else if (out.length + 1 + line.length <= maxChars) {
                out.append('\n').append(line)
            } else {
                break
            }
        }
        return out.toString()
    }

    private fun storageFile(context: Context): File =
        File(File(context.filesDir, DIR_NAME).apply { mkdirs() }, FILE_NAME)

    private fun readAllLocked(context: Context): List<CapturedNotification> {
        val file = storageFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(file.readText(Charsets.UTF_8))
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val pkg = obj.optString("packageName")
                    if (pkg.isBlank()) continue
                    add(
                        CapturedNotification(
                            id = obj.optString("id"),
                            packageName = pkg,
                            appLabel = obj.optString("appLabel"),
                            title = obj.optString("title"),
                            text = obj.optString("text"),
                            timestamp = obj.optLong("timestamp")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAllLocked(context: Context, entries: List<CapturedNotification>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("packageName", entry.packageName)
                    put("appLabel", entry.appLabel)
                    put("title", entry.title)
                    put("text", entry.text)
                    put("timestamp", entry.timestamp)
                }
            )
        }
        val target = storageFile(context)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(array.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(array.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }
}

/**
 * Fetches and normalizes RSS, Atom, JSON, and HTML feeds for Today widgets.
 */
internal object WidgetFeedFetcher {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val MAX_RESPONSE_BYTES = 200 * 1024
    private const val MAX_FEED_ITEMS = 15

    /** Fetches all configured [sources] on [Dispatchers.IO] and formats them into labeled sections. */
    suspend fun fetchAll(sources: List<WidgetFeedSource>, maxCharsPerFeed: Int = 5000): String {
        if (sources.isEmpty()) return ""
        return withContext(Dispatchers.IO) {
            coroutineScope {
                sources.map { source ->
                    async {
                        val heading = source.label.trim().ifBlank { source.url.trim() }
                        fetchOne(source.url, maxCharsPerFeed).fold(
                            onSuccess = { body ->
                                if (body.isBlank()) null else "[$heading]\n$body"
                            },
                            onFailure = { error ->
                                "[$heading]\n(Could not fetch: ${error.message ?: "error"})"
                            }
                        )
                    }
                }.awaitAll().filterNotNull().joinToString("\n\n")
            }
        }
    }

    /** Fetches a single HTTP/HTTPS URL, detects XML/JSON/HTML content, and returns text capped at [maxChars]. */
    internal fun fetchOne(url: String, maxChars: Int = 5000): Result<String> = runCatching {
        val trimmedUrl = url.trim()
        val parsedUri = URI(trimmedUrl)
        val scheme = parsedUri.scheme?.lowercase(Locale.ENGLISH)
        require(scheme == "http" || scheme == "https") { "Only http/https URLs are supported" }
        require(!parsedUri.host.isNullOrBlank()) { "URL host is missing" }

        val connection = (URL(trimmedUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Daymark/1.0")
        }

        val raw = try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            val charset = parseCharset(connection.contentType)
            connection.inputStream.use { stream ->
                val buffer = ByteArray(8 * 1024)
                val out = ByteArrayOutputStream()
                var total = 0
                while (total < MAX_RESPONSE_BYTES) {
                    val toRead = minOf(buffer.size, MAX_RESPONSE_BYTES - total)
                    val read = stream.read(buffer, 0, toRead)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    total += read
                }
                out.toString(charset.name())
            }
        } finally {
            connection.disconnect()
        }

        if (maxChars <= 0) return@runCatching ""
        val cleaned = raw.trimStart { it.isWhitespace() || it == '\uFEFF' }
        when {
            looksLikeFeedXml(cleaned) -> {
                val items = parseRssOrAtom(cleaned).take(MAX_FEED_ITEMS)
                if (items.isEmpty()) {
                    truncateCleanly(stripHtml(cleaned), maxChars)
                } else {
                    formatFeedItems(items, maxChars)
                }
            }
            cleaned.startsWith("{") || cleaned.startsWith("[") -> {
                truncateCleanly(cleaned, maxChars)
            }
            else -> {
                truncateCleanly(stripHtml(cleaned), maxChars)
            }
        }
    }

    /** Parses RSS `<item>` or Atom `<entry>` XML safely with external entity resolution disabled. */
    internal fun parseRssOrAtom(xml: String): List<FeedItem> {
        val cleaned = xml.trimStart { it.isWhitespace() || it == '\uFEFF' }
        if (cleaned.isEmpty()) return emptyList()

        return runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isXIncludeAware = false
                isExpandEntityReferences = false
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            }
            val builder = factory.newDocumentBuilder().apply {
                runCatching {
                    setEntityResolver { _, _ -> InputSource(StringReader("")) }
                }
            }
            val document = builder.parse(InputSource(StringReader(cleaned)))
            val rssNodes = document.getElementsByTagName("item")
            val entryNodes = if (rssNodes.length > 0) rssNodes else document.getElementsByTagName("entry")

            buildList(entryNodes.length) {
                for (i in 0 until entryNodes.length) {
                    val element = entryNodes.item(i) as? Element ?: continue
                    val title = stripHtml(childText(element, "title"))
                    val rawSummary = childText(element, "description", "summary", "content", "content:encoded", "encoded")
                    val summary = truncateCleanly(stripHtml(rawSummary), 300)
                    val published = childText(element, "pubDate", "published", "updated", "dc:date", "date")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    val link = extractLink(element)
                    if (title.isBlank() && summary.isBlank()) continue
                    add(FeedItem(title = title, summary = summary, published = published, link = link))
                }
            }
        }.getOrDefault(emptyList())
    }

    /** Strips scripts, styles, and HTML markup, decodes common entities, and normalizes whitespace. */
    internal fun stripHtml(html: String): String {
        if (html.isBlank()) return ""
        var text = html
            .replace(Regex("(?is)<script\\b[^>]*>.*?</script>"), " ")
            .replace(Regex("(?is)<style\\b[^>]*>.*?</style>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</?(p|div|li|tr|h[1-6]|blockquote|section|article)\\b[^>]*>"), "\n")
            .replace(Regex("<[^>]+>"), " ")

        text = decodeHtmlEntities(text)
        return text
            .lines()
            .map { it.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ").trim() }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun looksLikeFeedXml(trimmed: String): Boolean =
        trimmed.startsWith("<?xml", ignoreCase = true) ||
            trimmed.startsWith("<rss", ignoreCase = true) ||
            trimmed.startsWith("<feed", ignoreCase = true) ||
            trimmed.startsWith("<channel", ignoreCase = true)

    private fun parseCharset(contentType: String?): Charset {
        if (contentType.isNullOrBlank()) return Charsets.UTF_8
        val match = Regex("charset\\s*=\\s*\"?([A-Za-z0-9._-]+)\"?", RegexOption.IGNORE_CASE)
            .find(contentType)
            ?.groupValues
            ?.getOrNull(1)
        return match?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
    }

    private fun formatFeedItems(items: List<FeedItem>, maxChars: Int): String {
        val out = StringBuilder()
        for (item in items) {
            val headline = item.title.ifBlank { item.link }.ifBlank { "(untitled)" }
            val entryText = buildString {
                append("- ").append(headline)
                if (item.published.isNotBlank()) append(" (").append(item.published).append(')')
                if (item.summary.isNotBlank()) append("\n  ").append(item.summary)
            }
            if (out.isEmpty()) {
                if (entryText.length <= maxChars) {
                    out.append(entryText)
                } else {
                    out.append(truncateCleanly(entryText, maxChars))
                    break
                }
            } else if (out.length + 1 + entryText.length <= maxChars) {
                out.append('\n').append(entryText)
            } else {
                break
            }
        }
        return out.toString()
    }

    private fun childText(parent: Element, vararg tagNames: String): String {
        val children = parent.childNodes
        for (name in tagNames) {
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node.nodeType == Node.ELEMENT_NODE && node.nodeName.equals(name, ignoreCase = true)) {
                    val value = node.textContent?.trim().orEmpty()
                    if (value.isNotEmpty()) return value
                }
            }
        }
        return ""
    }

    private fun extractLink(element: Element): String {
        val children = element.childNodes
        var fallbackHref = ""
        var textLink = ""
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE || !node.nodeName.equals("link", ignoreCase = true)) continue
            val linkEl = node as Element
            val href = linkEl.getAttribute("href").trim()
            if (href.isNotEmpty()) {
                val rel = linkEl.getAttribute("rel").trim()
                if (rel.isEmpty() || rel.equals("alternate", ignoreCase = true)) return href
                if (fallbackHref.isEmpty()) fallbackHref = href
            }
            if (textLink.isEmpty()) {
                textLink = linkEl.textContent?.trim().orEmpty()
            }
        }
        return fallbackHref.ifEmpty { textLink }
    }

    private fun decodeHtmlEntities(input: String): String {
        val named = input
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")

        return Regex("&#(x?[0-9a-fA-F]+);").replace(named) { match ->
            val rawCode = match.groupValues[1]
            val codePoint = if (rawCode.startsWith("x", ignoreCase = true)) {
                rawCode.substring(1).toIntOrNull(16)
            } else {
                rawCode.toIntOrNull(10)
            }
            if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                String(Character.toChars(codePoint))
            } else {
                match.value
            }
        }
    }
}

/**
 * Summarizes the user's non-private Daymark agenda, notes, and saved links for Today widgets.
 */
internal object WidgetDaymarkContext {
    private const val MAX_RECENT_NOTES = 8
    private const val MAX_NOTE_SNIPPET_CHARS = 180

    /** Builds a calm summary of today's agenda plus up to 8 recent non-private notes/saves. */
    fun summarize(
        snapshot: BoardSnapshot,
        agenda: TodayAgenda,
        today: Long,
        nowMinute: Int,
        maxChars: Int = 4000
    ): String {
        if (maxChars <= 0) return ""
        val summary = buildString {
            append(TodayBrief.agendaText(agenda, today, nowMinute).trimEnd())

            val recentNotes = snapshot.cards
                .filter { !it.isPrivate && (it.kind == CardKind.NOTE || it.link.isNotBlank()) }
                .sortedByDescending { it.createdAt }
                .take(MAX_RECENT_NOTES)

            if (recentNotes.isNotEmpty()) {
                append("\n\nRecent notes & saves:")
                for (card in recentNotes) {
                    val title = card.title.trim().ifBlank { card.link.trim() }.ifBlank { "Untitled" }
                    val snippet = card.details.ifBlank { card.comment }
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(MAX_NOTE_SNIPPET_CHARS)
                    append("\n- ").append(title)
                    if (snippet.isNotEmpty()) append(": ").append(snippet)
                    if (card.link.isNotBlank() && card.title.isNotBlank()) {
                        append(" [").append(card.link.trim()).append(']')
                    }
                }
            }
        }
        return truncateCleanly(summary, maxChars)
    }
}

/**
 * Gathers all enabled context sections into a single structured prompt block for a Today widget.
 */
internal object WidgetSources {

    /**
     * Collects enabled Daymark, notification, Gmail, MCP tool, feed, and manual context sections.
     * Emits explicit status notes when access is missing or empty so the model does not invent items.
     */
    suspend fun gather(
        context: Context,
        snapshot: BoardSnapshot,
        agenda: TodayAgenda,
        today: Long,
        nowMinute: Int,
        includeDaymark: Boolean,
        includeNotifications: Boolean,
        notificationFilter: String,
        feeds: List<WidgetFeedSource>,
        manualContext: String,
        includeGmail: Boolean = false,
        gmailQuery: String = "newer_than:1d",
        mcpServerIds: List<String> = emptyList(),
        mcpRefreshCalls: List<McpRefreshCall> = emptyList()
    ): String {
        val sections = mutableListOf<String>()

        if (includeDaymark) {
            val daymarkText = WidgetDaymarkContext.summarize(snapshot, agenda, today, nowMinute)
            if (daymarkText.isNotBlank()) {
                sections += "=== DAYMARK AGENDA & NOTES ===\n$daymarkText"
            }
        }

        if (includeGmail) {
            val gmailText = GmailConnector.fetchForWidget(context, query = gmailQuery)
            if (gmailText.isNotBlank()) {
                sections += "=== GMAIL INBOX ===\n$gmailText"
            }
        }

        if (mcpServerIds.isNotEmpty()) {
            val selectedIds = mcpServerIds.toSet()
            val enabledServers = McpStore.list(context).filter { it.enabled && it.id in selectedIds }
            val serversById = enabledServers.associateBy { it.id }
            val activeCalls = mcpRefreshCalls.filter { it.serverId in serversById }
            if (activeCalls.isNotEmpty()) {
                val callOutputs = coroutineScope {
                    activeCalls.map { call ->
                        async(Dispatchers.IO) {
                            val server = serversById[call.serverId] ?: return@async null
                            val heading = "[${server.name} · ${call.toolName}]"
                            McpClient.callTool(context, server, call.toolName, call.argumentsJson).fold(
                                onSuccess = { body -> "$heading\n$body" },
                                onFailure = { err -> "$heading\n(Error: ${err.message ?: "tool failed"})" }
                            )
                        }
                    }.awaitAll().filterNotNull()
                }
                if (callOutputs.isNotEmpty()) {
                    sections += "=== CONNECTED MCP TOOLS ===\n" + callOutputs.joinToString("\n\n")
                }
            }
            if (enabledServers.isNotEmpty()) {
                val roster = enabledServers.joinToString("\n") { server ->
                    val toolList = if (server.cachedTools.isEmpty()) {
                        "(no cached tools)"
                    } else {
                        server.cachedTools.joinToString(", ") { it.name }
                    }
                    "- ${server.name}: $toolList"
                }
                sections += "=== CONNECTED MCP SERVERS ===\n$roster"
            } else {
                sections += "=== CONNECTED MCP SERVERS ===\n(Selected MCP servers are disabled or removed.)"
            }
        }

        if (includeNotifications) {
            val body = if (!WidgetNotifications.isEnabled(context)) {
                "(Notification access is not enabled yet)"
            } else {
                val items = WidgetNotifications.recent(context, filter = notificationFilter)
                if (items.isEmpty()) {
                    "(No matching notifications in the last 24 hours)"
                } else {
                    WidgetNotifications.formatForAi(items)
                }
            }
            sections += "=== RECENT PHONE NOTIFICATIONS ===\n$body"
        }

        if (feeds.isNotEmpty()) {
            val feedText = WidgetFeedFetcher.fetchAll(feeds)
            if (feedText.isNotBlank()) {
                sections += "=== FEEDS ===\n$feedText"
            }
        }

        val trimmedManual = manualContext.trim()
        if (trimmedManual.isNotEmpty()) {
            sections += "=== USER NOTES / PASTED INFO ===\n$trimmedManual"
        }

        return sections.joinToString("\n\n")
    }
}

private fun truncateCleanly(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    if (maxChars == 1) return text.take(1)
    return text.take(maxChars - 1).trimEnd() + "…"
}
