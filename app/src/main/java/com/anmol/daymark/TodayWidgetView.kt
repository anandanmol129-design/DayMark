package com.anmol.daymark

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.UUID

/** Tracks which `ON_OPEN` widgets have already refreshed in the current app session. */
private val sessionRefreshedWidgetIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

/**
 * Shared state and job runner for Today AI widgets, hoisted above `Today.kt`'s List/Columns
 * `Crossfade` so toggling layouts never duplicates active jobs or modal sheets.
 */
internal class TodayWidgetsController(
    private val appContext: android.content.Context,
    private val scope: CoroutineScope,
    internal var snapshot: BoardSnapshot,
    internal var agenda: TodayAgenda,
    internal var today: Long,
    internal var nowMinute: Int,
    internal var light: Boolean,
    internal var accent: Accent
) {
    var showCreate by mutableStateOf(false)
    var editingSpec by mutableStateOf<TodayWidgetSpec?>(null)
    var chattingSpec by mutableStateOf<Pair<TodayWidgetSpec, String?>?>(null)
    var pasteTarget by mutableStateOf<TodayWidgetSpec?>(null)
    var redesignTarget by mutableStateOf<TodayWidgetSpec?>(null)

    val jobs = mutableStateMapOf<String, Job>()
    val statuses = mutableStateMapOf<String, AiStatus?>()
    val progresses = mutableStateMapOf<String, String?>()

    val workingIds: Set<String>
        get() = jobs.keys

    fun openCreate() {
        showCreate = true
    }

    fun openChat(spec: TodayWidgetSpec, initialPrompt: String? = null) {
        val latest = TodayWidgetStore.get(appContext, spec.id) ?: spec
        chattingSpec = latest to initialPrompt
    }

    fun delete(spec: TodayWidgetSpec) {
        jobs.remove(spec.id)?.cancel()
        statuses.remove(spec.id)
        progresses.remove(spec.id)
        TodayWidgetStore.delete(appContext, spec.id)
    }

    fun refresh(spec: TodayWidgetSpec) {
        launchWidgetJob(spec.id, "Updating…") {
            val sourceText = withContext(Dispatchers.IO) { gatherSources(spec) }
            TodayWidgetRunner.refreshWidgetData(
                context = appContext,
                spec = spec,
                sourceText = sourceText,
                light = light,
                accent = accent,
                onStatus = { st -> scope.launch(Dispatchers.Main) { statuses[spec.id] = st } }
            )
        }
    }

    fun build(spec: TodayWidgetSpec) {
        launchWidgetJob(spec.id, "Designing widget…") {
            val sourceText = withContext(Dispatchers.IO) { gatherSources(spec) }
            TodayWidgetRunner.buildWidget(
                context = appContext,
                spec = spec,
                sourceText = sourceText,
                light = light,
                accent = accent,
                onStatus = { st -> scope.launch(Dispatchers.Main) { statuses[spec.id] = st } },
                onProgress = { msg -> scope.launch(Dispatchers.Main) { progresses[spec.id] = msg } }
            )
        }
    }

    fun redesign(spec: TodayWidgetSpec, instruction: String) {
        if (instruction.isBlank()) return
        launchWidgetJob(spec.id, "Redesigning…") {
            val sourceText = withContext(Dispatchers.IO) { gatherSources(spec) }
            TodayWidgetRunner.redesignTemplate(
                context = appContext,
                spec = spec,
                instruction = instruction,
                sourceText = sourceText,
                light = light,
                accent = accent,
                onStatus = { st -> scope.launch(Dispatchers.Main) { statuses[spec.id] = st } }
            )
        }
    }

    internal suspend fun gatherSources(spec: TodayWidgetSpec): String =
        WidgetSources.gather(
            context = appContext,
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

    private fun launchWidgetJob(id: String, initialProgress: String, block: suspend () -> TodayWidgetSpec) {
        if (jobs[id]?.isActive == true) return
        val problem = Ai.problem(appContext)
        if (problem != null) {
            TodayWidgetStore.get(appContext, id)?.let {
                TodayWidgetStore.upsert(appContext, it.copy(lastError = problem))
            }
            return
        }
        statuses[id] = null
        progresses[id] = initialProgress
        val job = scope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (statuses[id] !is AiStatus.Done) statuses.remove(id)
                progresses.remove(id)
                jobs.remove(id)
            }
        }
        jobs[id] = job
    }
}

/**
 * Remembers the [TodayWidgetsController], runs `DAILY` / `ON_OPEN` auto-refreshes, and mounts all
 * widget modal sheets and quick dialogs once outside `Today.kt`'s `Crossfade`.
 */
@Composable
internal fun rememberTodayWidgetsController(
    snapshot: BoardSnapshot,
    agenda: TodayAgenda,
    today: Long,
    nowMinute: Int
): TodayWidgetsController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember(context.applicationContext) {
        TodayWidgetStore.load(context)
        TodayWidgetsController(
            appContext = context.applicationContext,
            scope = scope,
            snapshot = snapshot,
            agenda = agenda,
            today = today,
            nowMinute = nowMinute,
            light = Look.light,
            accent = Look.accent
        )
    }

    controller.snapshot = snapshot
    controller.agenda = agenda
    controller.today = today
    controller.nowMinute = nowMinute
    controller.light = Look.light
    controller.accent = Look.accent

    val storeVersion = TodayWidgetStore.version
    val widgets = remember(storeVersion) { TodayWidgetStore.listOnToday(context) }

    LaunchedEffect(today, widgets.size) {
        if (Ai.problem(context) != null) return@LaunchedEffect
        widgets.forEach { spec ->
            if (spec.id in controller.workingIds) return@forEach
            val dueDaily = spec.refresh == WidgetRefresh.DAILY && spec.lastUpdatedDay < today
            val dueOnOpen = spec.refresh == WidgetRefresh.ON_OPEN && sessionRefreshedWidgetIds.add(spec.id)
            if (dueDaily || dueOnOpen) {
                controller.refresh(spec)
            }
        }
    }

    controller.chattingSpec?.let { (spec, initialPrompt) ->
        TodayWidgetChatSheet(
            spec = spec,
            initialPrompt = initialPrompt,
            controller = controller,
            onDismiss = { controller.chattingSpec = null }
        )
    }

    if (controller.showCreate || controller.editingSpec != null) {
        TodayWidgetEditorSheet(
            existing = controller.editingSpec,
            existingCount = TodayWidgetStore.list(context).size,
            onDismiss = {
                controller.showCreate = false
                controller.editingSpec = null
            },
            onSave = { savedSpec, rebuild ->
                TodayWidgetStore.upsert(context, savedSpec)
                controller.showCreate = false
                controller.editingSpec = null
                if (rebuild) {
                    controller.build(savedSpec)
                } else {
                    TodayWidgetStore.rebuildPreview(context, savedSpec.id, Look.light, Look.accent)
                }
            }
        )
    }

    controller.pasteTarget?.let { target ->
        PasteInfoDialog(
            spec = target,
            onDismiss = { controller.pasteTarget = null },
            onApply = { newManualContext ->
                val updated = target.copy(manualContext = newManualContext)
                TodayWidgetStore.upsert(context, updated)
                controller.pasteTarget = null
                controller.refresh(updated)
            }
        )
    }

    controller.redesignTarget?.let { target ->
        RedesignDialog(
            spec = target,
            onDismiss = { controller.redesignTarget = null },
            onApply = { instruction ->
                controller.redesignTarget = null
                controller.redesign(target, instruction)
            }
        )
    }

    return controller
}

/** Renders all configured Today AI widgets as calm Daymark cards. */
@Composable
internal fun TodayWidgetsList(controller: TodayWidgetsController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val storeVersion = TodayWidgetStore.version
    val widgets = remember(storeVersion) { TodayWidgetStore.listOnToday(context) }
    if (widgets.isEmpty()) return
    Column(modifier.fillMaxWidth()) {
        widgets.forEach { spec ->
            TodayWidgetCard(
                spec = spec,
                storeVersion = storeVersion,
                controller = controller
            )
        }
    }
}

@Composable
internal fun TodayWidgetCard(
    spec: TodayWidgetSpec,
    storeVersion: Int,
    controller: TodayWidgetsController,
    modifier: Modifier = Modifier,
    headerModifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val working = spec.id in controller.workingIds
    val status = controller.statuses[spec.id]
    val progress = controller.progresses[spec.id]
    val previewHtml = remember(storeVersion, spec.id) { TodayWidgetStore.readPreviewHtml(context, spec.id) }
    val lastAssistantMsg = remember(storeVersion, spec.id) {
        if (spec.interaction == WidgetInteraction.TALKABLE) {
            TodayWidgetStore.loadChat(context, spec.id).lastOrNull { !it.fromUser }?.text
        } else null
    }
    var menuOpen by remember { mutableStateOf(false) }

    SectionCard(modifier.padding(horizontal = 14.dp).padding(bottom = 18.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .animateContentSize(spring(stiffness = 500f))
        ) {
            Row(headerModifier, verticalAlignment = Alignment.CenterVertically) {
                Glyph(
                    if (spec.interaction == WidgetInteraction.TALKABLE) ZenIcon.Message else ZenIcon.Sparkle,
                    TodoBlue,
                    18.dp
                )
                Column(Modifier.padding(start = 10.dp).weight(1f)) {
                    Text(
                        spec.title,
                        color = TodoText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val subtitle = when {
                        working -> progress ?: "Updating…"
                        spec.lastUpdatedAt > 0L -> "Updated ${formatUpdatedTimestamp(spec.lastUpdatedAt)}"
                        else -> "Tap to build"
                    }
                    Text(
                        subtitle,
                        color = if (working) TodoBlue else TodoMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(
                    Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable(enabled = !working) { controller.refresh(spec) }
                        .alpha(if (working) 0.4f else 1f)
                        .semantics { contentDescription = "Refresh ${spec.title}" },
                    contentAlignment = Alignment.Center
                ) {
                    Glyph(ZenIcon.Repeat, TodoMuted, 16.dp)
                }
                Box {
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .clickable { menuOpen = true }
                            .semantics { contentDescription = "Widget options" },
                        contentAlignment = Alignment.Center
                    ) {
                        Glyph(ZenIcon.More, TodoMuted, 16.dp)
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        containerColor = SheetSolid,
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        DropdownMenuItem(
                            text = { Text("Update now", color = TodoText) },
                            enabled = !working,
                            onClick = { menuOpen = false; controller.refresh(spec) }
                        )
                        DropdownMenuItem(
                            text = { Text("Add / paste info", color = TodoText) },
                            onClick = { menuOpen = false; controller.pasteTarget = spec }
                        )
                        DropdownMenuItem(
                            text = { Text("Redesign look", color = TodoText) },
                            enabled = !working,
                            onClick = { menuOpen = false; controller.redesignTarget = spec }
                        )
                        DropdownMenuItem(
                            text = { Text("Edit widget", color = TodoText) },
                            onClick = { menuOpen = false; controller.editingSpec = spec }
                        )
                        DropdownMenuItem(
                            text = { Text("Remove from Today", color = TodoText) },
                            onClick = {
                                menuOpen = false
                                TodayWidgetStore.setOnToday(context, spec.id, false)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete", color = Danger) },
                            onClick = { menuOpen = false; controller.delete(spec) }
                        )
                    }
                }
            }

            Box(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                if (previewHtml != null) {
                    ArtifactWebView(
                        widgetId = spec.id,
                        previewHtml = previewHtml,
                        pinnedHeightDp = spec.pinnedHeightDp,
                        light = Look.light,
                        accent = Look.accent,
                        onAsk = { prompt -> controller.openChat(spec, prompt) }
                    )
                } else {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(TodoCardRaised)
                            .clickable(enabled = !working) { controller.build(spec) }
                            .padding(14.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Glyph(ZenIcon.Sparkle, TodoBlue, 16.dp)
                            Text(
                                if (working) (progress ?: "Building widget…") else "Tap to build widget",
                                color = TodoText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                        if (spec.prompt.isNotBlank()) {
                            Text(
                                spec.prompt,
                                color = TodoMuted,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                }
            }

            if (Ai.mode == AiMode.LOCAL) {
                AiStatusLine(status, Modifier.padding(top = 8.dp))
            }
            spec.lastError?.let { err ->
                Text(err, color = Danger, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }

            if (spec.interaction == WidgetInteraction.TALKABLE) {
                val previewLine = lastAssistantMsg
                    ?.replace('\n', ' ')
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                Row(
                    Modifier
                        .padding(top = 12.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(50))
                        .background(TodoCardRaised)
                        .clickable { controller.openChat(spec) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Glyph(ZenIcon.Message, TodoBlue, 15.dp)
                    Text(
                        previewLine ?: "Ask or update ${spec.title}…",
                        color = if (previewLine != null) TodoText else TodoMuted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
                    )
                    Glyph(ZenIcon.ArrowUpRight, TodoMuted, 15.dp)
                }
            }
        }
    }
}

private class WidgetBridge(
    var onHeightCallback: (Int) -> Unit,
    var onAskCallback: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onHeight(px: Int) {
        mainHandler.post { onHeightCallback(px) }
    }

    @JavascriptInterface
    fun onAsk(prompt: String) {
        mainHandler.post { onAskCallback(prompt) }
    }
}

private class ThemeHolder(var value: Pair<Boolean, Accent>)

/**
 * Sandboxed, transparent WebView displaying a widget's self-contained HTML artifact with automatic
 * height sizing and instant Daymark theme CSS updates.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ArtifactWebView(
    widgetId: String,
    previewHtml: String,
    pinnedHeightDp: Int,
    light: Boolean = Look.light,
    accent: Accent = Look.accent,
    onAsk: (String) -> Unit,
    themeOverride: Pair<Boolean, Accent>? = null
) {
    val context = LocalContext.current
    val effectiveTheme = themeOverride ?: (light to accent)
    var heightDp by remember(widgetId) { mutableIntStateOf(pinnedHeightDp.coerceIn(64, 960)) }
    val bridge = remember(widgetId) {
        WidgetBridge(
            onHeightCallback = { cssPx ->
                val clamped = cssPx.coerceIn(64, 960)
                if (kotlin.math.abs(clamped - heightDp) > 2) {
                    heightDp = clamped
                    TodayWidgetStore.updateHeight(context, widgetId, clamped)
                }
            },
            onAskCallback = onAsk
        )
    }
    bridge.onAskCallback = onAsk
    val themeHolder = remember(widgetId) { ThemeHolder(effectiveTheme) }
    themeHolder.value = effectiveTheme

    var webViewRef by remember(widgetId) { mutableStateOf<WebView?>(null) }
    var lastLoadedHtml by remember(widgetId) { mutableStateOf<String?>(null) }
    var lastThemeKey by remember(widgetId) { mutableStateOf<Pair<Boolean, Accent>?>(null) }

    DisposableEffect(widgetId) {
        onDispose {
            webViewRef?.let { wv ->
                wv.removeJavascriptInterface("DaymarkWidget")
                wv.destroy()
            }
            webViewRef = null
        }
    }

    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    blockNetworkLoads = true
                    loadsImagesAutomatically = false
                    setSupportZoom(false)
                    builtInZoomControls = false
                    displayZoomControls = false
                }
                addJavascriptInterface(bridge, "DaymarkWidget")
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url?.toString().orEmpty()
                        if (url.startsWith("http://", ignoreCase = true) ||
                            url.startsWith("https://", ignoreCase = true)
                        ) {
                            openLink(ctx, url)
                        }
                        return true
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        val (tLight, tAccent) = themeHolder.value
                        val cssLiteral = JSONObject.quote(TodayWidgetSkill.themeCss(tLight, tAccent))
                        view?.evaluateJavascript(
                            "if (window.applyDaymarkTheme) window.applyDaymarkTheme($cssLiteral);",
                            null
                        )
                    }
                }
                webViewRef = this
            }
        },
        update = { wv ->
            if (lastLoadedHtml != previewHtml) {
                lastLoadedHtml = previewHtml
                lastThemeKey = effectiveTheme
                wv.loadDataWithBaseURL("https://daymark.local/", previewHtml, "text/html", "utf-8", null)
            } else if (lastThemeKey != effectiveTheme) {
                lastThemeKey = effectiveTheme
                val cssLiteral = JSONObject.quote(
                    TodayWidgetSkill.themeCss(effectiveTheme.first, effectiveTheme.second)
                )
                wv.evaluateJavascript("if (window.applyDaymarkTheme) window.applyDaymarkTheme($cssLiteral);", null)
            }
        },
        modifier = Modifier.fillMaxWidth().height(heightDp.dp)
    )
}

/** Conversational bottom sheet for talkable widgets, persisting chat and updating `data.json` on `<widget_data>`. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TodayWidgetChatSheet(
    spec: TodayWidgetSpec,
    initialPrompt: String?,
    controller: TodayWidgetsController,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val messages = remember(spec.id) {
        mutableStateListOf<WidgetChatMessage>().apply { addAll(TodayWidgetStore.loadChat(context, spec.id)) }
    }
    var input by remember { mutableStateOf("") }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var streamingText by remember { mutableStateOf("") }
    var toolActivity by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<AiStatus?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val working = activeJob?.isActive == true
    val scroll = rememberScrollState()
    val gmailVersion = GmailConnector.version
    val mcpVersion = McpStore.version
    val latestSpecSnapshot = TodayWidgetStore.get(context, spec.id) ?: spec
    val availableTools = remember(latestSpecSnapshot, gmailVersion, mcpVersion) {
        AiTools.resolveForWidget(context, latestSpecSnapshot).first
    }

    fun send(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank() || working) return
        val historyTurns = messages.map { AiTurn(it.fromUser, it.text) }
        messages += WidgetChatMessage(fromUser = true, text = trimmed)
        TodayWidgetStore.saveChat(context, spec.id, messages.toList())
        error = null
        status = null
        toolActivity = null
        streamingText = ""

        val problem = Ai.problem(context)
        if (problem != null) {
            error = problem
            return
        }

        activeJob = scope.launch {
            runCatching {
                val latestSpec = TodayWidgetStore.get(context, spec.id) ?: spec
                val sourceContext = withContext(Dispatchers.IO) { controller.gatherSources(latestSpec) }
                val currentData = withContext(Dispatchers.IO) {
                    TodayWidgetStore.readData(context, latestSpec.id).orEmpty()
                }
                val systemPrompt = TodayWidgetSkill.chatSystemPrompt(latestSpec, currentData, sourceContext)
                AiTools.runChatWithTools(
                    context = context,
                    spec = latestSpec,
                    baseSystemPrompt = systemPrompt,
                    turns = historyTurns + AiTurn(true, trimmed),
                    maxTokens = 2500,
                    effort = AiEffort.MEDIUM,
                    onStatus = { st -> scope.launch(Dispatchers.Main) { status = st } },
                    onToolActivity = { act -> scope.launch(Dispatchers.Main) { toolActivity = act } },
                    onStreamVisible = { visible -> scope.launch(Dispatchers.Main) { streamingText = visible } }
                )
            }.onSuccess { runResult ->
                val (visibleReply, updatedDataJson) = TodayWidgetSkill.extractChatDataUpdate(runResult.finalReply)
                var didUpdateWidget = false
                if (updatedDataJson != null) {
                    val latestSpec = TodayWidgetStore.get(context, spec.id) ?: spec
                    TodayWidgetStore.saveDataAndPreview(
                        context = context,
                        id = latestSpec.id,
                        dataJson = updatedDataJson,
                        light = Look.light,
                        accent = Look.accent
                    )
                    TodayWidgetStore.upsert(
                        context,
                        latestSpec.copy(
                            lastUpdatedAt = System.currentTimeMillis(),
                            lastUpdatedDay = controller.today,
                            lastError = null
                        )
                    )
                    didUpdateWidget = true
                }
                val toolLabels = runResult.toolLogs.map { it.label }.distinct()
                val finalText = visibleReply.ifBlank {
                    if (didUpdateWidget) "Updated ${spec.title}." else ""
                }
                if (finalText.isNotBlank()) {
                    messages += WidgetChatMessage(
                        fromUser = false,
                        text = finalText,
                        updatedWidget = didUpdateWidget,
                        toolLabels = toolLabels
                    )
                    TodayWidgetStore.saveChat(context, spec.id, messages.toList())
                } else {
                    error = "No reply came back. Try again."
                }
            }.onFailure {
                error = if (it is CancellationException) "Stopped." else (it.message ?: "Something went wrong.")
            }
            if (status !is AiStatus.Done) status = null
            toolActivity = null
            streamingText = ""
            activeJob = null
        }
    }

    var consumedInitial by remember(spec.id, initialPrompt) { mutableStateOf(false) }
    LaunchedEffect(initialPrompt) {
        if (!consumedInitial && !initialPrompt.isNullOrBlank()) {
            consumedInitial = true
            send(initialPrompt)
        }
    }

    LaunchedEffect(messages.size, streamingText.length) {
        scroll.animateScrollTo(scroll.maxValue)
    }
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(imeBottom) {
        scroll.scrollTo(scroll.maxValue)
    }

    ModalBottomSheet(
        onDismissRequest = { activeJob?.cancel(); onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        containerColor = GlassSheet.copy(alpha = 1f),
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).imePadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 18.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(ZenIcon.Message, TodoBlue, 20.dp)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(spec.title, color = TodoText, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    val baseSubtitle = Ai.sourceLabel(context).ifBlank { "Widget chat" }
                    val chatSubtitle = if (availableTools.isEmpty()) {
                        baseSubtitle
                    } else {
                        "${availableTools.size} tool${if (availableTools.size == 1) "" else "s"} · $baseSubtitle"
                    }
                    Text(
                        chatSubtitle,
                        color = TodoMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (messages.isNotEmpty()) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !working) {
                                messages.clear()
                                TodayWidgetStore.clearChat(context, spec.id)
                            }
                            .semantics { contentDescription = "Clear chat" },
                        contentAlignment = Alignment.Center
                    ) {
                        Glyph(ZenIcon.Trash, TodoMuted, 18.dp)
                    }
                }
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable { activeJob?.cancel(); onDismiss() }
                        .semantics { contentDescription = "Close" },
                    contentAlignment = Alignment.Center
                ) {
                    Glyph(ZenIcon.Close, TodoMuted, 20.dp)
                }
            }

            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(horizontal = 20.dp)) {
                if (messages.isEmpty() && !working) {
                    Text(
                        "Ask follow-up questions about ${spec.title}, or ask to filter, reorganize, or update what the widget shows.",
                        color = TodoMuted,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                    )
                }
                messages.forEach { msg ->
                    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
                        if (msg.fromUser) {
                            Text(
                                msg.text,
                                color = TodoText,
                                fontSize = 14.sp,
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(TodoCardRaised)
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        } else {
                            SelectionContainer {
                                AiMarkdown(msg.text)
                            }
                            if (msg.updatedWidget || msg.toolLabels.isNotEmpty()) {
                                Row(
                                    Modifier
                                        .padding(top = 8.dp)
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (msg.updatedWidget) {
                                        Row(
                                            Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(GlassAccent)
                                                .padding(horizontal = 10.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Glyph(ZenIcon.Check, TodoText, 12.dp)
                                            Text(
                                                "Updated widget",
                                                color = TodoText,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier.padding(start = 5.dp)
                                            )
                                        }
                                    }
                                    msg.toolLabels.forEach { label ->
                                        Row(
                                            Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(TodoCardRaised)
                                                .padding(horizontal = 10.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Glyph(ZenIcon.Link, TodoBlue, 11.dp)
                                            Text(
                                                "Used $label",
                                                color = TodoMuted,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier.padding(start = 5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (working) {
                    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
                        toolActivity?.let { act ->
                            Row(
                                Modifier
                                    .padding(bottom = 6.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(GlassAccent)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Glyph(ZenIcon.Link, TodoBlue, 12.dp)
                                Text(
                                    act,
                                    color = TodoText,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(start = 6.dp)
                                )
                            }
                        }
                        if (streamingText.isNotBlank()) {
                            AiMarkdown(streamingText)
                        } else if (status == null && toolActivity == null) {
                            Text("Thinking…", color = TodoMuted, fontSize = 14.sp)
                        }
                        if (Ai.mode == AiMode.LOCAL) {
                            AiStatusLine(status, Modifier.padding(top = 8.dp))
                        }
                    }
                } else if (Ai.mode == AiMode.LOCAL && status != null) {
                    AiStatusLine(status, Modifier.padding(top = 8.dp))
                }
                error?.let { err ->
                    Text(err, color = Danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                }
                Spacer(Modifier.height(12.dp))
            }

            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(TodoCard)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it },
                        textStyle = TextStyle(color = TodoText, fontSize = 15.sp),
                        cursorBrush = SolidColor(TodoBlue),
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Send
                        ),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (input.isNotBlank() && !working) {
                                    val q = input
                                    input = ""
                                    send(q)
                                }
                            }
                        ),
                        decorationBox = { field ->
                            Box {
                                if (input.isEmpty()) {
                                    Text("Ask or update ${spec.title}…", color = TodoMuted, fontSize = 15.sp)
                                }
                                field()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val canSend = input.isNotBlank() && !working
                Box(
                    Modifier
                        .padding(start = 10.dp)
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(if (working || canSend) TodoBlue else TodoCardRaised)
                        .clickable(enabled = working || canSend) {
                            if (working) {
                                activeJob?.cancel()
                            } else {
                                val q = input
                                input = ""
                                send(q)
                            }
                        }
                        .semantics { contentDescription = if (working) "Stop" else "Send" },
                    contentAlignment = Alignment.Center
                ) {
                    Glyph(
                        if (working) ZenIcon.Stop else ZenIcon.ArrowUp,
                        if (working || canSend) OnAccent else TodoMuted,
                        20.dp
                    )
                }
            }
        }
    }
}

private enum class NotificationFilterKind(val label: String, val filterValue: String) {
    MAIL("Mail", "mail"),
    MESSAGES("Messages", "messages"),
    ALL("All", "all"),
    CUSTOM("Custom", "custom")
}

/** Modal editor for creating a new widget from presets or configuring an existing widget's prompt and sources. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TodayWidgetEditorSheet(
    existing: TodayWidgetSpec?,
    existingCount: Int,
    onDismiss: () -> Unit,
    onSave: (spec: TodayWidgetSpec, rebuild: Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var notificationsEnabled by remember { mutableStateOf(WidgetNotifications.isEnabled(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = WidgetNotifications.isEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val defaultSpec = remember(existing) {
        existing ?: PRESETS.first().spec.copy(id = UUID.randomUUID().toString(), order = existingCount)
    }

    var title by remember(defaultSpec.id) { mutableStateOf(defaultSpec.title) }
    var prompt by remember(defaultSpec.id) { mutableStateOf(defaultSpec.prompt) }
    var interaction by remember(defaultSpec.id) { mutableStateOf(defaultSpec.interaction) }
    var refresh by remember(defaultSpec.id) { mutableStateOf(defaultSpec.refresh) }
    var includeDaymark by remember(defaultSpec.id) { mutableStateOf(defaultSpec.includeDaymark) }
    var includeNotifications by remember(defaultSpec.id) { mutableStateOf(defaultSpec.includeNotifications) }

    val initialFilterKind = remember(defaultSpec.id) {
        when (defaultSpec.notificationFilter.lowercase(Locale.ROOT)) {
            "mail" -> NotificationFilterKind.MAIL
            "messages" -> NotificationFilterKind.MESSAGES
            "all" -> NotificationFilterKind.ALL
            else -> NotificationFilterKind.CUSTOM
        }
    }
    var filterKind by remember(defaultSpec.id) { mutableStateOf(initialFilterKind) }
    var customFilter by remember(defaultSpec.id) {
        mutableStateOf(
            if (initialFilterKind == NotificationFilterKind.CUSTOM) defaultSpec.notificationFilter else ""
        )
    }

    val feeds = remember(defaultSpec.id) {
        mutableStateListOf<WidgetFeedSource>().apply { addAll(defaultSpec.feeds) }
    }
    var newFeedLabel by remember { mutableStateOf("") }
    var newFeedUrl by remember { mutableStateOf("") }
    var manualContext by remember(defaultSpec.id) { mutableStateOf(defaultSpec.manualContext) }
    var selectedPresetName by remember(defaultSpec.id) {
        mutableStateOf(if (existing == null) PRESETS.first().name else null)
    }

    val aiProblem = Ai.problem(context)
    val canSave = title.isNotBlank() && prompt.isNotBlank()

    fun buildSpec(): TodayWidgetSpec {
        val resolvedFilter = when (filterKind) {
            NotificationFilterKind.CUSTOM -> customFilter.trim().ifBlank { "all" }
            else -> filterKind.filterValue
        }
        return if (existing != null) {
            existing.copy(
                title = title.trim(),
                prompt = prompt.trim(),
                interaction = interaction,
                refresh = refresh,
                includeDaymark = includeDaymark,
                includeNotifications = includeNotifications,
                notificationFilter = resolvedFilter,
                feeds = feeds.toList(),
                manualContext = manualContext.trim()
            )
        } else {
            TodayWidgetSpec(
                id = UUID.randomUUID().toString(),
                title = title.trim(),
                prompt = prompt.trim(),
                interaction = interaction,
                refresh = refresh,
                includeDaymark = includeDaymark,
                includeNotifications = includeNotifications,
                notificationFilter = resolvedFilter,
                feeds = feeds.toList(),
                manualContext = manualContext.trim(),
                order = existingCount
            )
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        containerColor = GlassSheet.copy(alpha = 1f),
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).imePadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 18.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(ZenIcon.Sparkle, TodoBlue, 20.dp)
                Text(
                    if (existing == null) "New Today widget" else "Edit widget",
                    color = TodoText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).padding(start = 10.dp)
                )
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .semantics { contentDescription = "Close" },
                    contentAlignment = Alignment.Center
                ) {
                    Glyph(ZenIcon.Close, TodoMuted, 20.dp)
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (!Ai.enabled || aiProblem != null) {
                    Surface(
                        color = TodoCard,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, Danger.copy(alpha = .45f))
                    ) {
                        Text(
                            aiProblem ?: "AI is off. Turn it on in Settings › AI to generate and refresh widgets.",
                            color = Danger,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }

                if (existing == null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorSectionHeading("Presets")
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            PRESETS.forEach { preset ->
                                val active = selectedPresetName == preset.name
                                Surface(
                                    color = if (active) GlassAccent else TodoCard,
                                    shape = RoundedCornerShape(16.dp),
                                    border = BorderStroke(1.dp, if (active) TodoBlue else TodoBorder),
                                    modifier = Modifier
                                        .width(188.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable {
                                            selectedPresetName = preset.name
                                            title = preset.spec.title
                                            prompt = preset.spec.prompt
                                            interaction = preset.spec.interaction
                                            refresh = preset.spec.refresh
                                            includeDaymark = preset.spec.includeDaymark
                                            includeNotifications = preset.spec.includeNotifications
                                            filterKind = when (preset.spec.notificationFilter) {
                                                "mail" -> NotificationFilterKind.MAIL
                                                "messages" -> NotificationFilterKind.MESSAGES
                                                "all" -> NotificationFilterKind.ALL
                                                else -> NotificationFilterKind.CUSTOM
                                            }
                                            customFilter = ""
                                            feeds.clear()
                                            feeds.addAll(preset.spec.feeds)
                                            manualContext = preset.spec.manualContext
                                        }
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(
                                            preset.name,
                                            color = TodoText,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            preset.subtitle,
                                            color = TodoMuted,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorSectionHeading("Title")
                    EditorTextField(
                        value = title,
                        onValueChange = { title = it },
                        placeholder = "e.g. Morning Mail Brief",
                        singleLine = true
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorSectionHeading("Goal / Prompt")
                    EditorTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        placeholder = "Describe what this widget should show and how it should look…",
                        singleLine = false,
                        minHeightDp = 88
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    EditorSectionHeading("Behavior")
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Interaction", color = TodoText, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        WidgetPillChoice(
                            options = WidgetInteraction.entries.map { it to it.label },
                            selected = interaction,
                            onSelect = { interaction = it }
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto-update", color = TodoText, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        WidgetPillChoice(
                            options = WidgetRefresh.entries.map { it to it.label },
                            selected = refresh,
                            onSelect = { refresh = it }
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    EditorSectionHeading("Sources")
                    Surface(
                        color = TodoCard,
                        shape = RoundedCornerShape(18.dp),
                        border = GlassStroke
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            SourceToggleRow(
                                icon = ZenIcon.File,
                                title = "DayMark data",
                                subtitle = "Today's agenda, tasks, habits, and recent notes",
                                checked = includeDaymark,
                                onCheckedChange = { includeDaymark = it }
                            )
                            RowDivider()
                            SourceToggleRow(
                                icon = ZenIcon.Bell,
                                title = "Phone notifications",
                                subtitle = "Recent captured notifications on this device",
                                checked = includeNotifications,
                                onCheckedChange = { includeNotifications = it }
                            )
                            if (includeNotifications) {
                                Column(
                                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                                        WidgetPillChoice(
                                            options = NotificationFilterKind.entries.map { it to it.label },
                                            selected = filterKind,
                                            onSelect = { filterKind = it }
                                        )
                                    }
                                    if (filterKind == NotificationFilterKind.CUSTOM) {
                                        EditorTextField(
                                            value = customFilter,
                                            onValueChange = { customFilter = it },
                                            placeholder = "App or keyword filter (e.g. slack, bank)",
                                            singleLine = true
                                        )
                                    }
                                    if (!notificationsEnabled) {
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(TodoCardRaised)
                                                .padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "Notification access is off for Daymark.",
                                                color = TodoMuted,
                                                fontSize = 12.sp,
                                                modifier = Modifier.weight(1f).padding(end = 10.dp)
                                            )
                                            Text(
                                                "Allow notification access",
                                                color = TodoBlue,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(50))
                                                    .background(GlassAccent)
                                                    .clickable { WidgetNotifications.openSettings(context) }
                                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Surface(
                        color = TodoCard,
                        shape = RoundedCornerShape(18.dp),
                        border = GlassStroke
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Glyph(ZenIcon.Link, TodoBlue, 18.dp)
                                Text(
                                    "Feeds (RSS / Atom / JSON)",
                                    color = TodoText,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                            feeds.forEachIndexed { index, feed ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(TodoCardRaised)
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        if (feed.label.isNotBlank()) {
                                            Text(feed.label, color = TodoText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                        }
                                        Text(
                                            feed.url,
                                            color = TodoMuted,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Box(
                                        Modifier
                                            .size(28.dp)
                                            .clip(CircleShape)
                                            .clickable { feeds.removeAt(index) }
                                            .semantics { contentDescription = "Remove feed" },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Glyph(ZenIcon.Close, TodoMuted, 15.dp)
                                    }
                                }
                            }
                            EditorTextField(
                                value = newFeedLabel,
                                onValueChange = { newFeedLabel = it },
                                placeholder = "Feed label (optional, e.g. Tech News)",
                                singleLine = true
                            )
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.weight(1f)) {
                                    EditorTextField(
                                        value = newFeedUrl,
                                        onValueChange = { newFeedUrl = it },
                                        placeholder = "https://example.com/feed.xml",
                                        singleLine = true,
                                        keyboardType = KeyboardType.Uri
                                    )
                                }
                                val canAddFeed = newFeedUrl.trim().startsWith("http://", ignoreCase = true) ||
                                    newFeedUrl.trim().startsWith("https://", ignoreCase = true)
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (canAddFeed) TodoBlue else TodoCardRaised)
                                        .clickable(enabled = canAddFeed) {
                                            feeds += WidgetFeedSource(newFeedLabel.trim(), newFeedUrl.trim())
                                            newFeedLabel = ""
                                            newFeedUrl = ""
                                        }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Glyph(ZenIcon.Plus, if (canAddFeed) OnAccent else TodoMuted, 15.dp)
                                    Text(
                                        "Add",
                                        color = if (canAddFeed) OnAccent else TodoMuted,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(start = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorSectionHeading("Manual / pasted info")
                        EditorTextField(
                            value = manualContext,
                            onValueChange = { manualContext = it },
                            placeholder = "Paste notes, links, schedules, or reference info for this widget…",
                            singleLine = false,
                            minHeightDp = 76
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (existing != null) {
                    Button(
                        onClick = { onSave(buildSpec(), false) },
                        enabled = canSave,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TodoCardRaised,
                            contentColor = TodoText,
                            disabledContainerColor = TodoCardRaised.copy(alpha = .5f),
                            disabledContentColor = TodoMuted
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save", fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = { onSave(buildSpec(), true) },
                        enabled = canSave,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TodoBlue,
                            contentColor = OnAccent,
                            disabledContainerColor = TodoCardRaised,
                            disabledContentColor = TodoMuted
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save & rebuild", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Button(
                        onClick = { onSave(buildSpec(), true) },
                        enabled = canSave,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TodoBlue,
                            contentColor = OnAccent,
                            disabledContainerColor = TodoCardRaised,
                            disabledContentColor = TodoMuted
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Create & build", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun PasteInfoDialog(
    spec: TodayWidgetSpec,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit
) {
    var text by remember(spec.id) { mutableStateOf(spec.manualContext) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GlassDialog,
        title = { DialogBlur(); Text("Info for ${spec.title}", color = TodoText) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Paste or update manual info for this widget. Updating applies it right away.",
                    color = TodoMuted,
                    fontSize = 13.sp
                )
                EditorTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = "Paste notes, snippets, or details…",
                    singleLine = false,
                    minHeightDp = 110
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onApply(text.trim()) },
                colors = ButtonDefaults.buttonColors(containerColor = TodoBlue, contentColor = OnAccent)
            ) {
                Text("Save & update")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TodoMuted) }
        }
    )
}

@Composable
private fun RedesignDialog(
    spec: TodayWidgetSpec,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit
) {
    var instruction by remember(spec.id) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GlassDialog,
        title = { DialogBlur(); Text("Redesign ${spec.title}", color = TodoText) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Describe how you'd like this widget to look or organize its information.",
                    color = TodoMuted,
                    fontSize = 13.sp
                )
                EditorTextField(
                    value = instruction,
                    onValueChange = { instruction = it },
                    placeholder = "e.g. Use a compact 2-column stat row and collapsible sections",
                    singleLine = false,
                    minHeightDp = 96
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onApply(instruction.trim()) },
                enabled = instruction.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = TodoBlue, contentColor = OnAccent)
            ) {
                Text("Redesign")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TodoMuted) }
        }
    )
}

/** Pill-row selector matching Daymark's `PillChoice` style in Settings. */
@Composable
internal fun <T> WidgetPillChoice(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    Row(Modifier.clip(RoundedCornerShape(50)).background(TodoCardRaised).padding(3.dp)) {
        options.forEach { (value, label) ->
            val active = value == selected
            Text(
                label,
                color = if (active) OnAccent else TodoMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (active) TodoBlue else Color.Transparent)
                    .clickable { onSelect(value) }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun EditorSectionHeading(text: String) {
    Text(
        text.uppercase(Locale.ROOT),
        color = TodoMuted,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp
    )
}

@Composable
private fun EditorTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean,
    minHeightDp: Int = 0,
    keyboardType: KeyboardType = KeyboardType.Text
) {
    Box(
        Modifier
            .fillMaxWidth()
            .then(if (minHeightDp > 0) Modifier.heightIn(min = minHeightDp.dp) else Modifier)
            .clip(RoundedCornerShape(14.dp))
            .background(TodoCardRaised)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            textStyle = TextStyle(color = TodoText, fontSize = 14.sp, lineHeight = 20.sp),
            cursorBrush = SolidColor(TodoBlue),
            keyboardOptions = KeyboardOptions(
                capitalization = if (keyboardType == KeyboardType.Uri) KeyboardCapitalization.None else KeyboardCapitalization.Sentences,
                keyboardType = keyboardType,
                autoCorrectEnabled = keyboardType != KeyboardType.Uri
            ),
            decorationBox = { field ->
                Box {
                    if (value.isEmpty()) {
                        Text(placeholder, color = TodoMuted.copy(alpha = .75f), fontSize = 14.sp, lineHeight = 20.sp)
                    }
                    field()
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SourceToggleRow(
    icon: ZenIcon,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(icon, TodoBlue, 18.dp)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, color = TodoText, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TodoMuted, fontSize = 12.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = OnAccent,
                checkedTrackColor = TodoBlue,
                uncheckedThumbColor = TodoMuted,
                uncheckedTrackColor = TodoCardRaised,
                uncheckedBorderColor = TodoBorder
            )
        )
    }
}

private fun formatUpdatedTimestamp(millis: Long): String {
    val zone = ZoneId.systemDefault()
    val zdt = Instant.ofEpochMilli(millis).atZone(zone)
    val today = LocalDate.now(zone)
    return if (zdt.toLocalDate() == today) {
        zdt.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))
    } else {
        zdt.format(DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.ENGLISH))
    }
}
