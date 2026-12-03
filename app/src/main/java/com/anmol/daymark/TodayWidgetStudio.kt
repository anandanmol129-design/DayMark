package com.anmol.daymark

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * Full-screen studio for managing Today AI widgets, inspecting notification/AI connections,
 * starting from templates, and building or previewing widgets in Dark or Light look before adding to Today.
 */
@Composable
internal fun TodayWidgetStudioScreen(
    snapshot: BoardSnapshot,
    onOpenAi: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    Ai.load(context)
    TodayWidgetStore.load(context)

    var editing by remember { mutableStateOf<TodayWidgetSpec?>(null) }
    BackHandler(enabled = editing != null) { editing = null }

    val blurred = LocalBackdrop.current
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(TodoBackground)
                blurred?.let { drawBlurred(it) } ?: drawEdgeGlow(Look.accent.topGlow, Look.accent.bottomGlow, EdgeGlowStrength)
                drawRect(PageTint)
            }
            .pointerInput(Unit) { detectTapGestures { } }
            .statusBarsPadding()
            .imePadding()
    ) {
        val activeEdit = editing
        if (activeEdit != null) {
            WidgetCreatorPage(
                initial = activeEdit,
                snapshot = snapshot,
                onOpenAi = onOpenAi,
                onDone = { editing = null },
                onBack = { editing = null }
            )
        } else {
            WidgetStudioHub(
                onOpenAi = onOpenAi,
                onBack = onBack,
                onEdit = { editing = it }
            )
        }
    }
}

@Composable
private fun WidgetStudioHub(
    onOpenAi: () -> Unit,
    onBack: () -> Unit,
    onEdit: (TodayWidgetSpec) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val storeVersion = TodayWidgetStore.version
    val widgets = remember(storeVersion) { TodayWidgetStore.list(context) }

    var notifAllowed by remember { mutableStateOf(WidgetNotifications.isEnabled(context)) }
    var mailAlertsCount by remember { mutableStateOf(WidgetNotifications.recent(context, "mail", 24).size) }
    var peekOpen by remember { mutableStateOf(false) }
    var gmailSheetOpen by remember { mutableStateOf(false) }
    var mcpSheetTarget by remember { mutableStateOf<Pair<Boolean, McpServerConfig?>?>(null) }

    val gmailVersion = GmailConnector.version
    val mcpVersion = McpStore.version
    val gmailConnected = remember(gmailVersion) { GmailConnector.isConnected(context) }
    val gmailEmail = remember(gmailVersion) { GmailConnector.accountEmail(context) }
    val mcpServers = remember(mcpVersion) { McpStore.list(context) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifAllowed = WidgetNotifications.isEnabled(context)
                mailAlertsCount = WidgetNotifications.recent(context, "mail", 24).size
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(
                    ZenIcon.ChevronLeft,
                    TodoText,
                    24.dp,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onBack)
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                )
                Text(
                    "Today widgets",
                    color = TodoText,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(TodoBlue)
                        .clickable {
                            val blank = PRESETS.last().spec
                            onEdit(
                                blank.copy(
                                    id = UUID.randomUUID().toString(),
                                    onToday = false,
                                    order = widgets.size
                                )
                            )
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Glyph(ZenIcon.Plus, OnAccent, 15.dp)
                    Text(
                        "New",
                        color = OnAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 5.dp)
                    )
                }
            }
        }

        item {
            SettingsSection("Connections") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { gmailSheetOpen = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Inbox, TodoBlue, 20.dp) }
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            "Gmail",
                            color = TodoText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            if (gmailConnected) {
                                "Connected · ${gmailEmail.ifBlank { "Signed in" }}"
                            } else {
                                "Off · Tap to connect Google account"
                            },
                            color = if (gmailConnected) TodoBlue else TodoMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        if (gmailConnected) "Manage" else "Setup",
                        color = TodoText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(TodoCardRaised)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
                SettingsDivider()
                mcpServers.forEach { server ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { mcpSheetTarget = true to server }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Link, TodoBlue, 19.dp) }
                        Column(Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                server.name,
                                color = TodoText,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val mcpSub = when {
                                !server.enabled -> "Disabled · ${server.url}"
                                !server.lastError.isNullOrBlank() -> "Error · ${server.lastError}"
                                else -> "${server.cachedTools.size} tool${if (server.cachedTools.size == 1) "" else "s"} · ${server.url}"
                            }
                            Text(
                                mcpSub,
                                color = when {
                                    !server.enabled -> TodoMuted
                                    !server.lastError.isNullOrBlank() -> Danger
                                    else -> TodoBlue
                                },
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Glyph(ZenIcon.ChevronRight, TodoMuted, 17.dp)
                    }
                    SettingsDivider()
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { mcpSheetTarget = true to null }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Plus, TodoBlue, 20.dp) }
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            "Add MCP server",
                            color = TodoText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Connect remote HTTP / SSE tools & services",
                            color = TodoMuted,
                            fontSize = 12.sp
                        )
                    }
                    Glyph(ZenIcon.ChevronRight, TodoMuted, 17.dp)
                }
                SettingsDivider()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { WidgetNotifications.openSettings(context) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Bell, TodoBlue, 20.dp) }
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            "Phone & mail notifications",
                            color = TodoText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            if (notifAllowed) {
                                "Connected · $mailAlertsCount mail alerts (24h)"
                            } else {
                                "Off · Tap to allow"
                            },
                            color = if (notifAllowed) TodoBlue else TodoMuted,
                            fontSize = 12.sp
                        )
                    }
                    Text(
                        "Peek",
                        color = TodoText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(TodoCardRaised)
                            .clickable {
                                notifAllowed = WidgetNotifications.isEnabled(context)
                                mailAlertsCount = WidgetNotifications.recent(context, "mail", 24).size
                                peekOpen = true
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
                SettingsDivider()
                val aiLabel = Ai.sourceLabel(context).ifBlank { "Off · Turn on in Settings › AI" }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenAi)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Sparkle, TodoBlue, 20.dp) }
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("AI model", color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(
                            aiLabel,
                            color = if (Ai.enabled) TodoMuted else Danger,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Glyph(ZenIcon.ChevronRight, TodoMuted, 17.dp)
                }
            }
        }

        item {
            SettingsSection("Your widgets") {
                if (widgets.isEmpty()) {
                    Text(
                        "No widgets yet. Pick a starter template below or tap + New to build one.",
                        color = TodoMuted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                    )
                } else {
                    widgets.forEachIndexed { index, spec ->
                        if (index > 0) SettingsDivider()
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onEdit(spec) }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.width(34.dp)) {
                                Glyph(
                                    if (spec.interaction == WidgetInteraction.TALKABLE) ZenIcon.Message else ZenIcon.LayoutGrid,
                                    TodoBlue,
                                    19.dp
                                )
                            }
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(
                                    spec.title.ifBlank { "Untitled widget" },
                                    color = TodoText,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    buildWidgetRowSubtitle(spec),
                                    color = TodoMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(end = 6.dp)
                            ) {
                                Text("On Today", color = TodoMuted, fontSize = 10.sp)
                                Switch(
                                    checked = spec.onToday,
                                    onCheckedChange = { checked ->
                                        TodayWidgetStore.setOnToday(context, spec.id, checked)
                                    },
                                    colors = studioSwitchColors()
                                )
                            }
                            Box(
                                Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .clickable { TodayWidgetStore.delete(context, spec.id) }
                                    .semantics { contentDescription = "Delete ${spec.title}" },
                                contentAlignment = Alignment.Center
                            ) {
                                Glyph(ZenIcon.Trash, TodoMuted, 17.dp)
                            }
                        }
                    }
                }
            }
        }

        item {
            SettingsSection("Starter templates") {
                PRESETS.forEachIndexed { index, preset ->
                    if (index > 0) SettingsDivider()
                    val icon = when {
                        preset.spec.includeNotifications -> ZenIcon.Bell
                        preset.name.contains("Feed", ignoreCase = true) -> ZenIcon.Link
                        preset.spec.includeDaymark -> ZenIcon.Sun
                        else -> ZenIcon.Plus
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                onEdit(
                                    preset.spec.copy(
                                        id = UUID.randomUUID().toString(),
                                        onToday = false,
                                        order = widgets.size
                                    )
                                )
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.width(36.dp)) { Glyph(icon, TodoBlue, 19.dp) }
                        Column(Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(preset.name, color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text(
                                preset.subtitle,
                                color = TodoMuted,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                        Glyph(ZenIcon.ChevronRight, TodoMuted, 17.dp)
                    }
                }
            }
        }
    }

    if (peekOpen) {
        NotificationPeekDialog(
            notifAllowed = notifAllowed,
            onOpenSettings = { WidgetNotifications.openSettings(context) },
            onDismiss = { peekOpen = false }
        )
    }

    if (gmailSheetOpen) {
        GmailConnectionSheet(onDismiss = { gmailSheetOpen = false })
    }

    mcpSheetTarget?.let { (_, serverToEdit) ->
        McpServerSheet(
            initial = serverToEdit,
            onDismiss = { mcpSheetTarget = null }
        )
    }
}

@Composable
private fun NotificationPeekDialog(
    notifAllowed: Boolean,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var filter by remember { mutableStateOf("mail") }
    val items = remember(filter) { WidgetNotifications.recent(context, filter, 24) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GlassDialog,
        title = {
            DialogBlur()
            Text("Captured notifications (24h)", color = TodoText, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                WidgetPillChoice(
                    options = listOf("mail" to "Mail", "all" to "All"),
                    selected = filter,
                    onSelect = { filter = it }
                )
                if (!notifAllowed) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(TodoCardRaised)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Notification access is off.",
                            color = TodoMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "Allow",
                            color = TodoBlue,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(GlassAccent)
                                .clickable(onClick = onOpenSettings)
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
                if (items.isEmpty()) {
                    Text(
                        if (filter == "mail") {
                            "No mail notifications captured in the last 24 hours."
                        } else {
                            "No notifications captured in the last 24 hours."
                        },
                        color = TodoMuted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                } else {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 340.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items.take(30).forEach { item ->
                            NotificationSnippetCard(item)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = TodoBlue) }
        }
    )
}

private enum class StudioNotificationFilter(val label: String, val filterValue: String) {
    MAIL("Mail", "mail"),
    MESSAGES("Messages", "messages"),
    ALL("All", "all"),
    CUSTOM("Custom", "custom")
}

private sealed interface FeedTestState {
    data object Loading : FeedTestState
    data class Ok(val snippet: String) : FeedTestState
    data class Err(val message: String) : FeedTestState
}

/**
 * Full-page editor, connection tester, and live Dark/Light visual checker for a single Today AI widget.
 */
@Composable
internal fun WidgetCreatorPage(
    initial: TodayWidgetSpec,
    snapshot: BoardSnapshot,
    onOpenAi: () -> Unit,
    onDone: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val storeVersion = TodayWidgetStore.version
    var savedSpec by remember(initial.id) { mutableStateOf(TodayWidgetStore.get(context, initial.id) ?: initial) }
    val previewHtml = remember(storeVersion, initial.id) { TodayWidgetStore.readPreviewHtml(context, initial.id) }

    var title by remember(initial.id) { mutableStateOf(initial.title) }
    var prompt by remember(initial.id) { mutableStateOf(initial.prompt) }
    var interaction by remember(initial.id) { mutableStateOf(initial.interaction) }
    var refresh by remember(initial.id) { mutableStateOf(initial.refresh) }
    var includeDaymark by remember(initial.id) { mutableStateOf(initial.includeDaymark) }
    var includeNotifications by remember(initial.id) { mutableStateOf(initial.includeNotifications) }
    var includeGmail by remember(initial.id) { mutableStateOf(initial.includeGmail) }
    var gmailQuery by remember(initial.id) { mutableStateOf(initial.gmailQuery.ifBlank { "newer_than:1d" }) }
    val selectedMcpIds = remember(initial.id) {
        mutableStateListOf<String>().apply { addAll(initial.mcpServerIds) }
    }
    val mcpRefreshCalls = remember(initial.id) {
        mutableStateListOf<McpRefreshCall>().apply { addAll(initial.mcpRefreshCalls) }
    }

    val gmailVersion = GmailConnector.version
    val mcpVersion = McpStore.version
    val gmailConnected = remember(gmailVersion) { GmailConnector.isConnected(context) }
    val gmailEmail = remember(gmailVersion) { GmailConnector.accountEmail(context) }
    val allMcpServers = remember(mcpVersion) { McpStore.list(context) }

    var gmailSheetOpen by remember(initial.id) { mutableStateOf(false) }
    var mcpSheetTarget by remember(initial.id) { mutableStateOf<Pair<Boolean, McpServerConfig?>?>(null) }
    var gmailTestState by remember(initial.id) { mutableStateOf<FeedTestState?>(null) }
    val mcpToolTests = remember(initial.id) { mutableStateMapOf<String, FeedTestState>() }

    val initialFilterKind = remember(initial.id) {
        when (initial.notificationFilter.lowercase(Locale.ROOT)) {
            "mail" -> StudioNotificationFilter.MAIL
            "messages" -> StudioNotificationFilter.MESSAGES
            "all" -> StudioNotificationFilter.ALL
            else -> StudioNotificationFilter.CUSTOM
        }
    }
    var filterKind by remember(initial.id) { mutableStateOf(initialFilterKind) }
    var customFilter by remember(initial.id) {
        mutableStateOf(if (initialFilterKind == StudioNotificationFilter.CUSTOM) initial.notificationFilter else "")
    }

    val feeds = remember(initial.id) {
        mutableStateListOf<WidgetFeedSource>().apply { addAll(initial.feeds) }
    }
    var newFeedLabel by remember(initial.id) { mutableStateOf("") }
    var newFeedUrl by remember(initial.id) { mutableStateOf("") }
    val feedTests = remember(initial.id) { mutableStateMapOf<String, FeedTestState>() }

    var manualContext by remember(initial.id) { mutableStateOf(initial.manualContext) }
    var previewLight by remember(initial.id) { mutableStateOf(Look.light) }
    var tweakText by remember(initial.id) { mutableStateOf("") }
    var showNotifSnippets by remember(initial.id) { mutableStateOf(false) }

    var notifAllowed by remember { mutableStateOf(WidgetNotifications.isEnabled(context)) }
    var resumeTick by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifAllowed = WidgetNotifications.isEnabled(context)
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val resolvedFilter = when (filterKind) {
        StudioNotificationFilter.CUSTOM -> customFilter.trim().ifBlank { "all" }
        else -> filterKind.filterValue
    }
    val recentNotifications = remember(resolvedFilter, resumeTick, includeNotifications) {
        if (includeNotifications) WidgetNotifications.recent(context, resolvedFilter, 24) else emptyList()
    }

    var activeJob by remember(initial.id) { mutableStateOf<Job?>(null) }
    var status by remember(initial.id) { mutableStateOf<AiStatus?>(null) }
    var progressText by remember(initial.id) { mutableStateOf<String?>(null) }
    var localError by remember(initial.id) { mutableStateOf<String?>(null) }
    var chattingSpec by remember(initial.id) { mutableStateOf<Pair<TodayWidgetSpec, String?>?>(null) }

    val working = activeJob?.isActive == true
    val aiProblem = Ai.problem(context)
    val canSave = title.isNotBlank() && prompt.isNotBlank()

    fun currentAgendaContext(): Triple<TodayAgenda, Long, Int> {
        val now = LocalDateTime.now()
        val today = now.toLocalDate().toEpochDay()
        val nowMinute = now.hour * 60 + now.minute
        return Triple(todayAgenda(snapshot, today, nowMinute), today, nowMinute)
    }

    val (agendaNow, todayNow, minuteNow) = currentAgendaContext()
    val chatController = remember(initial.id, context.applicationContext) {
        TodayWidgetsController(
            appContext = context.applicationContext,
            scope = scope,
            snapshot = snapshot,
            agenda = agendaNow,
            today = todayNow,
            nowMinute = minuteNow,
            light = previewLight,
            accent = Look.accent
        )
    }
    chatController.snapshot = snapshot
    chatController.agenda = agendaNow
    chatController.today = todayNow
    chatController.nowMinute = minuteNow
    chatController.light = previewLight
    chatController.accent = Look.accent

    fun buildSpec(onTodayOverride: Boolean = savedSpec.onToday): TodayWidgetSpec {
        val latest = TodayWidgetStore.get(context, initial.id) ?: savedSpec
        return latest.copy(
            title = title.trim(),
            prompt = prompt.trim(),
            interaction = interaction,
            refresh = refresh,
            includeDaymark = includeDaymark,
            includeNotifications = includeNotifications,
            notificationFilter = resolvedFilter,
            includeGmail = includeGmail,
            gmailQuery = gmailQuery.trim().ifBlank { "newer_than:1d" },
            mcpServerIds = selectedMcpIds.toList(),
            mcpRefreshCalls = mcpRefreshCalls.filter { it.serverId in selectedMcpIds },
            feeds = feeds.toList(),
            manualContext = manualContext.trim(),
            onToday = onTodayOverride
        )
    }

    suspend fun gatherSources(spec: TodayWidgetSpec): String {
        val (agenda, today, nowMinute) = currentAgendaContext()
        return WidgetSources.gather(
            context = context,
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
    }

    fun launchPreviewJob(initialProgress: String, block: suspend (TodayWidgetSpec) -> TodayWidgetSpec) {
        if (working) return
        val problem = Ai.problem(context)
        if (problem != null) {
            localError = problem
            return
        }
        val draft = buildSpec()
        TodayWidgetStore.upsert(context, draft)
        savedSpec = draft
        localError = null
        status = null
        progressText = initialProgress
        activeJob = scope.launch {
            try {
                val result = block(draft)
                savedSpec = result
                localError = result.lastError
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                localError = t.message ?: "Something went wrong."
            } finally {
                if (status !is AiStatus.Done) status = null
                progressText = null
                activeJob = null
            }
        }
    }

    fun buildAndPreview() {
        if (!canSave) return
        launchPreviewJob("Designing widget…") { draft ->
            val sourceText = withContext(Dispatchers.IO) { gatherSources(draft) }
            TodayWidgetRunner.buildWidget(
                context = context,
                spec = draft,
                sourceText = sourceText,
                light = previewLight,
                accent = Look.accent,
                onStatus = { st -> scope.launch(Dispatchers.Main) { status = st } },
                onProgress = { msg -> scope.launch(Dispatchers.Main) { progressText = msg } }
            )
        }
    }

    fun refreshPreviewData() {
        if (!canSave) return
        launchPreviewJob("Refreshing data…") { draft ->
            val sourceText = withContext(Dispatchers.IO) { gatherSources(draft) }
            TodayWidgetRunner.refreshWidgetData(
                context = context,
                spec = draft,
                sourceText = sourceText,
                light = previewLight,
                accent = Look.accent,
                onStatus = { st -> scope.launch(Dispatchers.Main) { status = st } }
            )
        }
    }

    fun applyDesignTweak() {
        val instruction = tweakText.trim()
        if (instruction.isBlank() || !canSave) return
        launchPreviewJob("Applying tweak…") { draft ->
            val sourceText = withContext(Dispatchers.IO) { gatherSources(draft) }
            val result = TodayWidgetRunner.redesignTemplate(
                context = context,
                spec = draft,
                instruction = instruction,
                sourceText = sourceText,
                light = previewLight,
                accent = Look.accent,
                onStatus = { st -> scope.launch(Dispatchers.Main) { status = st } }
            )
            if (result.lastError == null) {
                tweakText = ""
            }
            result
        }
    }

    fun openTestChat(initialPrompt: String? = null) {
        val draft = buildSpec()
        TodayWidgetStore.upsert(context, draft)
        savedSpec = draft
        chattingSpec = draft to initialPrompt
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Glyph(
                ZenIcon.ChevronLeft,
                TodoText,
                24.dp,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onBack)
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            )
            Text(
                title.trim().ifBlank { "Create widget" },
                color = TodoText,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 10.dp)
            )
            Text(
                if (savedSpec.onToday) "Save" else "Add to Today",
                color = if (canSave) OnAccent else TodoMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (canSave) TodoBlue else TodoCardRaised)
                    .clickable(enabled = canSave) {
                        val target = buildSpec(onTodayOverride = true)
                        TodayWidgetStore.upsert(context, target)
                        onDone()
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            )
        }

        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!Ai.enabled || aiProblem != null) {
                item {
                    Surface(
                        color = TodoCard,
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, Danger.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenAi)
                    ) {
                        Row(
                            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(
                                    aiProblem ?: "AI is off. Turn it on in Settings › AI.",
                                    color = Danger,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp
                                )
                                Text(
                                    "Tap to open AI settings",
                                    color = TodoMuted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            Glyph(ZenIcon.ChevronRight, TodoMuted, 16.dp)
                        }
                    }
                }
            }

            // 1. Setup
            item {
                SettingsSection("Setup") {
                    Column(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        StudioFieldLabel("Title")
                        StudioTextField(
                            value = title,
                            onValueChange = { title = it },
                            placeholder = "e.g. Morning Mail Brief",
                            singleLine = true
                        )
                        StudioFieldLabel("Goal / Prompt")
                        StudioTextField(
                            value = prompt,
                            onValueChange = { prompt = it },
                            placeholder = "Describe what this widget should show and how it should look…",
                            singleLine = false,
                            minHeightDp = 92
                        )
                    }
                    SettingsDivider()
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Interaction", color = TodoText, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        WidgetPillChoice(
                            options = WidgetInteraction.entries.map { it to it.label },
                            selected = interaction,
                            onSelect = { interaction = it }
                        )
                    }
                    SettingsDivider()
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Auto-update", color = TodoText, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        WidgetPillChoice(
                            options = WidgetRefresh.entries.map { it to it.label },
                            selected = refresh,
                            onSelect = { refresh = it }
                        )
                    }
                }
            }

            // 2. Connections
            item {
                SettingsSection("Connections") {
                    StudioToggleRow(
                        icon = ZenIcon.Inbox,
                        title = "Gmail",
                        subtitle = if (gmailConnected) {
                            "Connected · ${gmailEmail.ifBlank { "Signed in" }}"
                        } else {
                            "Off · Connect Google account for inbox & search"
                        },
                        checked = includeGmail,
                        onCheckedChange = { includeGmail = it }
                    )
                    if (includeGmail) {
                        Column(
                            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (!gmailConnected) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(TodoCardRaised)
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Gmail isn't connected yet.",
                                        color = TodoMuted,
                                        fontSize = 12.sp,
                                        modifier = Modifier.weight(1f).padding(end = 10.dp)
                                    )
                                    Text(
                                        "Connect Gmail",
                                        color = TodoBlue,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(GlassAccent)
                                            .clickable { gmailSheetOpen = true }
                                            .padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            } else {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(Modifier.weight(1f)) {
                                        StudioTextField(
                                            value = gmailQuery,
                                            onValueChange = { gmailQuery = it },
                                            placeholder = "Gmail search query (e.g. newer_than:1d)",
                                            singleLine = true,
                                            keyboardType = KeyboardType.Uri
                                        )
                                    }
                                    val testingGmail = gmailTestState is FeedTestState.Loading
                                    Text(
                                        if (testingGmail) "Testing…" else "Test",
                                        color = if (testingGmail) TodoMuted else TodoBlue,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(GlassAccent)
                                            .clickable(enabled = !testingGmail) {
                                                gmailTestState = FeedTestState.Loading
                                                scope.launch {
                                                    val q = gmailQuery.trim().ifBlank { "newer_than:1d" }
                                                    GmailConnector.searchMessages(context, q, maxResults = 5).fold(
                                                        onSuccess = { msgs ->
                                                            gmailTestState = if (msgs.isEmpty()) {
                                                                FeedTestState.Ok("0 emails matched \"$q\"")
                                                            } else {
                                                                FeedTestState.Ok("${msgs.size} matched · ${msgs.first().subject}")
                                                            }
                                                        },
                                                        onFailure = { err ->
                                                            gmailTestState = FeedTestState.Err(err.message ?: "Gmail test failed")
                                                        }
                                                    )
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 9.dp)
                                    )
                                }
                                Row(
                                    Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    listOf(
                                        "Last 24h" to "newer_than:1d",
                                        "Unread" to "is:unread",
                                        "Primary" to "category:primary newer_than:2d",
                                        "Important" to "is:important newer_than:3d"
                                    ).forEach { (chipLabel, queryVal) ->
                                        val active = gmailQuery.trim() == queryVal
                                        Text(
                                            chipLabel,
                                            color = if (active) OnAccent else TodoMuted,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(if (active) TodoBlue else TodoCardRaised)
                                                .clickable { gmailQuery = queryVal }
                                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                        )
                                    }
                                }
                                when (val st = gmailTestState) {
                                    is FeedTestState.Ok -> Text(
                                        "OK · ${st.snippet}",
                                        color = TodoBlue,
                                        fontSize = 11.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    is FeedTestState.Err -> Text(
                                        "Error · ${st.message}",
                                        color = Danger,
                                        fontSize = 11.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    FeedTestState.Loading, null -> Unit
                                }
                            }
                        }
                    }

                    SettingsDivider()

                    Column(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Glyph(ZenIcon.Link, TodoBlue, 18.dp)
                            Text(
                                "MCP servers & tools",
                                color = TodoText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f).padding(start = 8.dp)
                            )
                            Text(
                                "+ Add",
                                color = TodoBlue,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(GlassAccent)
                                    .clickable { mcpSheetTarget = true to null }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }

                        if (allMcpServers.isEmpty()) {
                            Text(
                                "No MCP servers added yet. Add a remote server to call live tools in chat or on refresh.",
                                color = TodoMuted,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        } else {
                            allMcpServers.forEach { server ->
                                val selected = server.id in selectedMcpIds
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(TodoCardRaised)
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                if (selected) {
                                                    selectedMcpIds.remove(server.id)
                                                } else {
                                                    selectedMcpIds.add(server.id)
                                                }
                                            },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text(
                                                server.name,
                                                color = TodoText,
                                                fontSize = 13.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                if (!server.enabled) {
                                                    "Disabled in Connections · ${server.url}"
                                                } else {
                                                    "${server.cachedTools.size} tool${if (server.cachedTools.size == 1) "" else "s"} · ${server.url}"
                                                },
                                                color = if (server.enabled) TodoMuted else Danger,
                                                fontSize = 11.5.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Text(
                                            "Edit",
                                            color = TodoBlue,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier
                                                .padding(end = 8.dp)
                                                .clip(RoundedCornerShape(50))
                                                .background(GlassAccent)
                                                .clickable { mcpSheetTarget = true to server }
                                                .padding(horizontal = 9.dp, vertical = 4.dp)
                                        )
                                        Switch(
                                            checked = selected,
                                            onCheckedChange = { checked ->
                                                if (checked && server.id !in selectedMcpIds) {
                                                    selectedMcpIds.add(server.id)
                                                } else if (!checked) {
                                                    selectedMcpIds.remove(server.id)
                                                }
                                            },
                                            colors = studioSwitchColors()
                                        )
                                    }

                                    if (selected) {
                                        if (server.cachedTools.isEmpty()) {
                                            Text(
                                                "No discovered tools cached. Tap Edit › Test & discover tools.",
                                                color = TodoMuted,
                                                fontSize = 11.5.sp
                                            )
                                        } else {
                                            StudioFieldLabel("Auto-run on refresh (optional)")
                                            Row(
                                                Modifier.horizontalScroll(rememberScrollState()),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                server.cachedTools.forEach { tool ->
                                                    val active = mcpRefreshCalls.any {
                                                        it.serverId == server.id && it.toolName == tool.name
                                                    }
                                                    Text(
                                                        tool.name,
                                                        color = if (active) OnAccent else TodoText,
                                                        fontSize = 11.5.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(50))
                                                            .background(if (active) TodoBlue else TodoCard)
                                                            .clickable {
                                                                if (active) {
                                                                    mcpRefreshCalls.removeAll {
                                                                        it.serverId == server.id && it.toolName == tool.name
                                                                    }
                                                                } else {
                                                                    mcpRefreshCalls.add(
                                                                        McpRefreshCall(server.id, tool.name, "{}")
                                                                    )
                                                                }
                                                            }
                                                            .padding(horizontal = 10.dp, vertical = 5.dp)
                                                    )
                                                }
                                            }
                                            mcpRefreshCalls.forEachIndexed { idx, call ->
                                                if (call.serverId != server.id) return@forEachIndexed
                                                val testKey = "${server.id}:${call.toolName}"
                                                val testState = mcpToolTests[testKey]
                                                Column(
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(TodoCard)
                                                        .padding(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        Text(
                                                            call.toolName,
                                                            color = TodoText,
                                                            fontSize = 12.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                        val runningTest = testState is FeedTestState.Loading
                                                        Text(
                                                            if (runningTest) "Testing…" else "Test",
                                                            color = if (runningTest) TodoMuted else TodoBlue,
                                                            fontSize = 11.5.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(50))
                                                                .background(GlassAccent)
                                                                .clickable(enabled = !runningTest) {
                                                                    mcpToolTests[testKey] = FeedTestState.Loading
                                                                    scope.launch {
                                                                        McpClient.callTool(
                                                                            context = context,
                                                                            server = server,
                                                                            toolName = call.toolName,
                                                                            argumentsJson = call.argumentsJson
                                                                        ).fold(
                                                                            onSuccess = { out ->
                                                                                val snippet = out.replace(Regex("\\s+"), " ").trim().take(120)
                                                                                mcpToolTests[testKey] = FeedTestState.Ok(snippet.ifBlank { "Success" })
                                                                            },
                                                                            onFailure = { err ->
                                                                                mcpToolTests[testKey] = FeedTestState.Err(err.message ?: "Call failed")
                                                                            }
                                                                        )
                                                                    }
                                                                }
                                                                .padding(horizontal = 9.dp, vertical = 4.dp)
                                                        )
                                                        Box(
                                                            Modifier
                                                                .padding(start = 6.dp)
                                                                .size(24.dp)
                                                                .clip(CircleShape)
                                                                .clickable {
                                                                    mcpToolTests.remove(testKey)
                                                                    mcpRefreshCalls.removeAt(idx)
                                                                }
                                                                .semantics { contentDescription = "Remove refresh call" },
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            Glyph(ZenIcon.Close, TodoMuted, 13.dp)
                                                        }
                                                    }
                                                    StudioTextField(
                                                        value = call.argumentsJson,
                                                        onValueChange = { updatedArgs ->
                                                            mcpRefreshCalls[idx] = call.copy(argumentsJson = updatedArgs)
                                                        },
                                                        placeholder = """{"limit":5}""",
                                                        singleLine = true,
                                                        keyboardType = KeyboardType.Uri
                                                    )
                                                    when (testState) {
                                                        is FeedTestState.Ok -> Text(
                                                            "OK · ${testState.snippet}",
                                                            color = TodoBlue,
                                                            fontSize = 11.sp,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        is FeedTestState.Err -> Text(
                                                            "Error · ${testState.message}",
                                                            color = Danger,
                                                            fontSize = 11.sp,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        FeedTestState.Loading, null -> Unit
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    SettingsDivider()

                    StudioToggleRow(
                        icon = ZenIcon.Bell,
                        title = "Phone & mail notifications",
                        subtitle = if (notifAllowed) {
                            "Access allowed · ${recentNotifications.size} matching in 24h"
                        } else {
                            "Notification access needed to read incoming alerts"
                        },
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
                                    options = StudioNotificationFilter.entries.map { it to it.label },
                                    selected = filterKind,
                                    onSelect = { filterKind = it }
                                )
                            }
                            if (filterKind == StudioNotificationFilter.CUSTOM) {
                                StudioTextField(
                                    value = customFilter,
                                    onValueChange = { customFilter = it },
                                    placeholder = "App or keyword filter (e.g. gmail, slack)",
                                    singleLine = true
                                )
                            }
                            if (!notifAllowed) {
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
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(TodoCardRaised)
                                    .clickable { showNotifSnippets = !showNotifSnippets }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "${recentNotifications.size} captured in 24h",
                                    color = TodoText,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    if (showNotifSnippets) "Hide" else "Show recent",
                                    color = TodoBlue,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            if (showNotifSnippets) {
                                if (recentNotifications.isEmpty()) {
                                    Text(
                                        "No matching notifications captured in the last 24 hours.",
                                        color = TodoMuted,
                                        fontSize = 12.sp
                                    )
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        recentNotifications.take(8).forEach { entry ->
                                            NotificationSnippetCard(entry)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    SettingsDivider()

                    StudioToggleRow(
                        icon = ZenIcon.File,
                        title = "DayMark data",
                        subtitle = "Agenda, habits, and non-private notes",
                        checked = includeDaymark,
                        onCheckedChange = { includeDaymark = it }
                    )

                    SettingsDivider()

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
                            val testState = feedTests[feed.url]
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(TodoCardRaised)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                        if (feed.label.isNotBlank()) {
                                            Text(
                                                feed.label,
                                                color = TodoText,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                        Text(
                                            feed.url,
                                            color = TodoMuted,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    val testing = testState is FeedTestState.Loading
                                    Text(
                                        if (testing) "Testing…" else "Test",
                                        color = if (testing) TodoMuted else TodoBlue,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(GlassAccent)
                                            .clickable(enabled = !testing) {
                                                feedTests[feed.url] = FeedTestState.Loading
                                                scope.launch {
                                                    val res = withContext(Dispatchers.IO) {
                                                        WidgetFeedFetcher.fetchOne(feed.url, maxChars = 600)
                                                    }
                                                    feedTests[feed.url] = res.fold(
                                                        onSuccess = { body ->
                                                            val snippet = body.replace(Regex("\\s+"), " ").trim().take(140)
                                                            FeedTestState.Ok(snippet.ifBlank { "Fetched (empty body)" })
                                                        },
                                                        onFailure = { err ->
                                                            FeedTestState.Err(err.message ?: "Fetch failed")
                                                        }
                                                    )
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                    Box(
                                        Modifier
                                            .padding(start = 6.dp)
                                            .size(28.dp)
                                            .clip(CircleShape)
                                            .clickable {
                                                feedTests.remove(feed.url)
                                                feeds.removeAt(index)
                                            }
                                            .semantics { contentDescription = "Remove feed" },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Glyph(ZenIcon.Close, TodoMuted, 15.dp)
                                    }
                                }
                                when (testState) {
                                    is FeedTestState.Ok -> Text(
                                        "OK · ${testState.snippet}",
                                        color = TodoBlue,
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    is FeedTestState.Err -> Text(
                                        "Error · ${testState.message}",
                                        color = Danger,
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    FeedTestState.Loading, null -> Unit
                                }
                            }
                        }

                        StudioTextField(
                            value = newFeedLabel,
                            onValueChange = { newFeedLabel = it },
                            placeholder = "Label (optional, e.g. Hacker News)",
                            singleLine = true
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(Modifier.weight(1f)) {
                                StudioTextField(
                                    value = newFeedUrl,
                                    onValueChange = { newFeedUrl = it },
                                    placeholder = "https://example.com/feed.xml",
                                    singleLine = true,
                                    keyboardType = KeyboardType.Uri
                                )
                            }
                            val trimmedUrl = newFeedUrl.trim()
                            val canAddFeed = trimmedUrl.startsWith("http://", ignoreCase = true) ||
                                trimmedUrl.startsWith("https://", ignoreCase = true)
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (canAddFeed) TodoBlue else TodoCardRaised)
                                    .clickable(enabled = canAddFeed) {
                                        feeds += WidgetFeedSource(newFeedLabel.trim(), trimmedUrl)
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

                    SettingsDivider()

                    Column(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StudioFieldLabel("Sample / pasted info")
                        StudioTextField(
                            value = manualContext,
                            onValueChange = { manualContext = it },
                            placeholder = "Paste sample emails, notes, or reference info to test or drive static info…",
                            singleLine = false,
                            minHeightDp = 80
                        )
                    }
                }
            }

            // 3. Visual check & preview
            item {
                SettingsSection("Visual check & preview") {
                    Column(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            val canBuild = canSave && !working && aiProblem == null
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (canBuild) TodoBlue else TodoCardRaised)
                                    .clickable(enabled = canBuild) { buildAndPreview() }
                                    .alpha(if (canBuild) 1f else 0.55f)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Glyph(ZenIcon.Sparkle, if (canBuild) OnAccent else TodoMuted, 15.dp)
                                Text(
                                    if (working && progressText != null) progressText!! else "Build & preview",
                                    color = if (canBuild) OnAccent else TodoMuted,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 6.dp)
                                )
                            }
                            val canRefresh = canSave && !working && aiProblem == null && previewHtml != null
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(TodoCardRaised)
                                    .clickable(enabled = canRefresh) { refreshPreviewData() }
                                    .alpha(if (canRefresh) 1f else 0.5f)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Glyph(ZenIcon.Repeat, TodoText, 15.dp)
                                Text(
                                    "Refresh data",
                                    color = TodoText,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(start = 6.dp)
                                )
                            }
                        }

                        if (Ai.mode == AiMode.LOCAL || status != null) {
                            AiStatusLine(status)
                        }
                        val displayError = localError ?: savedSpec.lastError
                        if (!displayError.isNullOrBlank()) {
                            Text(displayError, color = Danger, fontSize = 12.sp, lineHeight = 17.sp)
                        }

                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Preview look", color = TodoText, fontSize = 13.sp, modifier = Modifier.weight(1f))
                            WidgetPillChoice(
                                options = listOf(false to "Dark", true to "Light"),
                                selected = previewLight,
                                onSelect = { previewLight = it }
                            )
                        }

                        val previewSurfaceColor = if (previewLight) Color(0xFFFFFFFF) else Color(0xFF1D1D1B)
                        val previewPlaceholderColor = if (previewLight) Color(0xFF75685F) else Color(0xFFA39F96)
                        Surface(
                            color = previewSurfaceColor,
                            shape = RoundedCornerShape(18.dp),
                            border = GlassStroke,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(Modifier.fillMaxWidth().padding(14.dp)) {
                                if (previewHtml != null) {
                                    ArtifactWebView(
                                        widgetId = savedSpec.id,
                                        previewHtml = previewHtml,
                                        pinnedHeightDp = savedSpec.pinnedHeightDp,
                                        light = previewLight,
                                        accent = Look.accent,
                                        onAsk = { askPrompt -> openTestChat(askPrompt) },
                                        themeOverride = previewLight to Look.accent
                                    )
                                } else {
                                    Text(
                                        "Tap Build & preview to generate and inspect the widget",
                                        color = previewPlaceholderColor,
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp
                                    )
                                }
                            }
                        }

                        if (interaction == WidgetInteraction.TALKABLE) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(50))
                                        .background(TodoCardRaised)
                                        .clickable { openTestChat() }
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Glyph(ZenIcon.Message, TodoBlue, 14.dp)
                                    Text(
                                        "Ask or update ${title.trim().ifBlank { "widget" }}…",
                                        color = TodoMuted,
                                        fontSize = 12.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                                    )
                                    Glyph(ZenIcon.ArrowUpRight, TodoMuted, 14.dp)
                                }
                                Text(
                                    "Test chat",
                                    color = TodoBlue,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(GlassAccent)
                                        .clickable { openTestChat() }
                                        .padding(horizontal = 12.dp, vertical = 9.dp)
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            StudioFieldLabel("Design tweak")
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(Modifier.weight(1f)) {
                                    StudioTextField(
                                        value = tweakText,
                                        onValueChange = { tweakText = it },
                                        placeholder = "Tweak layout or style…",
                                        singleLine = true
                                    )
                                }
                                val canApply = tweakText.isNotBlank() && canSave && !working && aiProblem == null && previewHtml != null
                                Text(
                                    "Apply",
                                    color = if (canApply) OnAccent else TodoMuted,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (canApply) TodoBlue else TodoCardRaised)
                                        .clickable(enabled = canApply) { applyDesignTweak() }
                                        .padding(horizontal = 14.dp, vertical = 10.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 4. Publish bar
            item {
                Column(
                    Modifier.fillMaxWidth().navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!savedSpec.onToday) {
                        Button(
                            onClick = {
                                val target = buildSpec(onTodayOverride = true)
                                TodayWidgetStore.upsert(context, target)
                                onDone()
                            },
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
                            Text("Add to Today", fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = {
                                val target = buildSpec(onTodayOverride = true)
                                TodayWidgetStore.upsert(context, target)
                                onDone()
                            },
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
                            Text("Save changes", fontWeight = FontWeight.SemiBold)
                        }
                        Button(
                            onClick = {
                                val target = buildSpec(onTodayOverride = false)
                                TodayWidgetStore.upsert(context, target)
                                onDone()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TodoCardRaised,
                                contentColor = TodoText
                            ),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Remove from Today", fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }

    chattingSpec?.let { (spec, initialPrompt) ->
        TodayWidgetChatSheet(
            spec = spec,
            initialPrompt = initialPrompt,
            controller = chatController,
            onDismiss = { chattingSpec = null }
        )
    }

    if (gmailSheetOpen) {
        GmailConnectionSheet(onDismiss = { gmailSheetOpen = false })
    }

    mcpSheetTarget?.let { (_, editingServer) ->
        val isAdding = editingServer == null
        McpServerSheet(
            initial = editingServer,
            onDismiss = { mcpSheetTarget = null },
            onSaved = { savedServer ->
                if (isAdding && savedServer.id !in selectedMcpIds) {
                    selectedMcpIds.add(savedServer.id)
                }
            }
        )
    }
}

private fun buildWidgetRowSubtitle(spec: TodayWidgetSpec): String {
    val sources = buildList {
        if (spec.includeGmail) add("Gmail")
        if (spec.mcpServerIds.isNotEmpty()) {
            add("${spec.mcpServerIds.size} MCP")
        }
        if (spec.includeNotifications) {
            add(
                when (spec.notificationFilter.lowercase(Locale.ROOT)) {
                    "mail" -> "Mail alerts"
                    "messages" -> "Messages"
                    "all" -> "All alerts"
                    else -> spec.notificationFilter
                }
            )
        }
        if (spec.includeDaymark) add("DayMark")
        if (spec.feeds.isNotEmpty()) {
            add(if (spec.feeds.size == 1) "1 feed" else "${spec.feeds.size} feeds")
        }
        if (spec.manualContext.isNotBlank()) add("Manual info")
    }
    val sourceSummary = if (sources.isEmpty()) "No sources" else sources.joinToString(", ")
    return "${spec.interaction.label} · $sourceSummary"
}

@Composable
private fun NotificationSnippetCard(entry: CapturedNotification) {
    val timeText = remember(entry.timestamp) {
        Instant.ofEpochMilli(entry.timestamp)
            .atZone(ZoneId.systemDefault())
            .toLocalTime()
            .format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))
    }
    val appName = entry.appLabel.ifBlank { entry.packageName }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(TodoCardRaised)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                appName,
                color = TodoBlue,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(timeText, color = TodoMuted, fontSize = 11.sp)
        }
        if (entry.title.isNotBlank()) {
            Text(
                entry.title,
                color = TodoText,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (entry.text.isNotBlank()) {
            Text(
                entry.text.replace('\n', ' '),
                color = TodoMuted,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun studioSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = OnAccent,
    checkedTrackColor = TodoBlue,
    uncheckedThumbColor = TodoMuted,
    uncheckedTrackColor = TodoCardRaised,
    uncheckedBorderColor = TodoBorder
)

@Composable
internal fun StudioFieldLabel(text: String) {
    Text(
        text.uppercase(Locale.ROOT),
        color = TodoMuted,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.8.sp
    )
}

@Composable
internal fun StudioTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean,
    minHeightDp: Int = 0,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false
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
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                capitalization = if (keyboardType == KeyboardType.Uri || keyboardType == KeyboardType.Password) {
                    KeyboardCapitalization.None
                } else {
                    KeyboardCapitalization.Sentences
                },
                keyboardType = keyboardType,
                autoCorrectEnabled = keyboardType != KeyboardType.Uri && keyboardType != KeyboardType.Password
            ),
            decorationBox = { field ->
                Box {
                    if (value.isEmpty()) {
                        Text(placeholder, color = TodoMuted.copy(alpha = 0.75f), fontSize = 14.sp, lineHeight = 20.sp)
                    }
                    field()
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun StudioToggleRow(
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
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(36.dp)) { Glyph(icon, TodoBlue, 20.dp) }
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TodoMuted, fontSize = 12.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = studioSwitchColors()
        )
    }
}
