package com.anmol.daymark

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Settings › AI: off, a cloud model with your own key, or a model downloaded to the phone. */
@Composable
internal fun AiSettingsScreen(onBack: () -> Unit, onOpenWidgets: () -> Unit = {}) {
    val context = LocalContext.current
    Ai.load(context)
    val blurred = LocalBackdrop.current
    Box(
        Modifier.fillMaxSize()
            .drawBehind {
                drawRect(TodoBackground)
                blurred?.let { drawBlurred(it) } ?: drawEdgeGlow(Look.accent.topGlow, Look.accent.bottomGlow, EdgeGlowStrength)
                drawRect(PageTint)
            }
            .pointerInput(Unit) { detectTapGestures { } }
            .statusBarsPadding()
            .imePadding()
    ) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Glyph(ZenIcon.ChevronLeft, TodoText, 24.dp, modifier = Modifier.clip(CircleShape).clickable(onClick = onBack).padding(horizontal = 12.dp, vertical = 2.dp))
                    Text("AI", color = TodoText, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            item {
                SettingsSection("Assistant") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Sparkle, TodoBlue, 20.dp) }
                        Text("Runs", color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        PillChoice(AiMode.entries.map { it to it.label }, Ai.mode) { Ai.setMode(context, it) }
                    }
                }
                Note(when (Ai.mode) {
                    AiMode.OFF -> "Turn the assistant on to get a brief of your day on Today, and to summarise, tidy up and ask about your notes."
                    AiMode.CLOUD -> "Cloud models are the most capable. What you ask about (your agenda, or the note you're in) is sent to the provider you pick, using your own API key. Private notes are never sent."
                    AiMode.LOCAL -> "A model runs on this phone, so nothing leaves it, and it works offline. Answers are slower and simpler than a cloud model's."
                })
            }
            when (Ai.mode) {
                AiMode.CLOUD -> item { CloudSettings() }
                AiMode.LOCAL -> item { LocalSettings() }
                AiMode.OFF -> Unit
            }
            if (Ai.enabled) {
                item {
                    var notifAllowed by remember { mutableStateOf(WidgetNotifications.isEnabled(context)) }
                    val lifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) notifAllowed = WidgetNotifications.isEnabled(context)
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                    }
                    SettingsSection("Today") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Sun, TodoBlue, 20.dp) }
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text("Day brief", color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                Text("A few lines on what's on and where to start", color = TodoMuted, fontSize = 12.sp)
                            }
                        }
                        Row(Modifier.fillMaxWidth().padding(start = 52.dp, end = 16.dp, bottom = 12.dp)) {
                            PillChoice(BriefMode.entries.map { it to it.label }, Ai.brief) { Ai.setBrief(context, it) }
                        }
                        SettingsDivider()
                        Row(
                            Modifier.fillMaxWidth().clickable { WidgetNotifications.openSettings(context) }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Bell, TodoBlue, 20.dp) }
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text("Notification access", color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                Text("Used by Today widgets such as Daily mail summary", color = TodoMuted, fontSize = 12.sp)
                            }
                            Text(if (notifAllowed) "Allowed" else "Off", color = if (notifAllowed) TodoBlue else TodoMuted, fontSize = 14.sp, modifier = Modifier.padding(end = 6.dp))
                            Glyph(ZenIcon.ChevronRight, TodoMuted, 17.dp)
                        }
                        SettingsDivider()
                        SettingsRow(ZenIcon.LayoutGrid, "Today widgets", "Create, connect Gmail & feeds, preview & add to Today", onClick = onOpenWidgets)
                    }
                    Note("Notifications are stored only on this phone and are only sent to your chosen AI model when refreshing a widget that uses them.")
                }
                item { TestRow() }
            }
        }
    }
}

@Composable
private fun Note(text: String, color: androidx.compose.ui.graphics.Color = TodoMuted) =
    Text(text, color = color, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 8.dp))

@Composable
private fun CloudSettings() {
    val context = LocalContext.current
    val provider = Ai.provider
    Column {
        SettingsSection("Provider") {
            Picker(
                icon = ZenIcon.Link, title = "Provider", value = provider.label,
                options = AiProvider.entries.map { it.label }, selected = provider.label, searchable = false,
                onPick = { label -> AiProvider.entries.first { it.label == label }.let { if (it != provider) Ai.setProvider(context, it) } }
            )
            if (provider.editableUrl) {
                SettingsDivider()
                key(provider) {
                    var url by remember { mutableStateOf(Ai.url(context, provider)) }
                    Field("Server address", url, provider.baseUrl.ifBlank { "https://…/v1" }) { url = it; Ai.setUrl(context, provider, it) }
                }
            }
            SettingsDivider()
            key(provider) { KeyRow(provider) }
            SettingsDivider()
            key(provider) { ModelPicker(provider) }
        }
        Note(
            provider.note.ifBlank { "Your key is stored encrypted on this phone and only sent to ${provider.label}." } +
                if (provider.needsKey && provider.keyPage.isNotBlank()) " Get a key at ${provider.keyPage}." else ""
        )
    }
}

/** A labelled row that opens a drop-down list; long lists get a search box at the top. */
@Composable
private fun Picker(
    icon: ZenIcon, title: String, value: String, options: List<String>, selected: String?,
    placeholder: String = "Choose…", enabled: Boolean = true, searchable: Boolean = options.size > 10, footer: (@Composable (close: () -> Unit) -> Unit)? = null, onPick: (String) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(36.dp)) { Glyph(icon, TodoBlue, 20.dp) }
        Text(title, color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(84.dp))
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(TodoCardRaised)
                    .clickable(enabled = enabled) { open = true; query = "" }.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    value.ifBlank { placeholder }, color = if (value.isBlank() || !enabled) TodoMuted else TodoText, fontSize = 14.sp,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                Glyph(ZenIcon.ChevronDown, TodoMuted, 16.dp, modifier = Modifier.padding(start = 6.dp))
            }
            androidx.compose.material3.DropdownMenu(
                expanded = open, onDismissRequest = { open = false },
                containerColor = SheetSolid, shape = RoundedCornerShape(16.dp),
                modifier = Modifier.heightIn(max = 380.dp).widthIn(min = 240.dp)
            ) {
                if (searchable) Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(TodoCardRaised).padding(horizontal = 10.dp, vertical = 8.dp)) {
                    BasicTextField(
                        value = query, onValueChange = { query = it }, singleLine = true,
                        textStyle = TextStyle(color = TodoText, fontSize = 14.sp), cursorBrush = SolidColor(TodoBlue),
                        decorationBox = { field -> Box { if (query.isEmpty()) Text("Search ${options.size} models", color = TodoMuted, fontSize = 14.sp); field() } },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                options.filter { query.isBlank() || it.contains(query.trim(), ignoreCase = true) }.forEach { option ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(option, color = TodoText, fontSize = 14.sp, maxLines = 2) },
                        trailingIcon = if (option == selected) ({ Glyph(ZenIcon.Check, TodoBlue, 16.dp) }) else null,
                        onClick = { open = false; onPick(option) }
                    )
                }
                footer?.invoke { open = false }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, hint: String, secret: Boolean = false, onChange: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(label, color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Box(Modifier.padding(top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(TodoCardRaised).padding(horizontal = 12.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value, onValueChange = onChange, singleLine = true,
                textStyle = TextStyle(color = TodoText, fontSize = 14.sp),
                cursorBrush = SolidColor(TodoBlue),
                visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri, autoCorrectEnabled = false),
                decorationBox = { field -> Box { if (value.isEmpty()) Text(hint, color = TodoMuted.copy(alpha = .7f), fontSize = 14.sp); field() } },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** The API key: saved (shown by its last four characters) or a box to paste one into. */
@Composable
private fun KeyRow(provider: AiProvider) {
    val context = LocalContext.current
    val saved = remember(Ai.version) { Ai.hasKey(context, provider) }
    var typing by remember { mutableStateOf("") }
    var changing by remember { mutableStateOf(false) }
    if (saved && !changing) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Lock, TodoBlue, 20.dp) }
        Column(Modifier.weight(1f)) {
            Text("API key", color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text("•••• " + Ai.keyTail(context, provider), color = TodoMuted, fontSize = 13.sp)
        }
        Action("Change", TodoBlue) { changing = true }
        Box(Modifier.width(8.dp))
        Action("Remove", Danger) { Ai.saveKey(context, provider, "") }
    } else Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(36.dp)) { Glyph(ZenIcon.Lock, TodoBlue, 20.dp) }
            Text(if (provider.needsKey) "API key" else "API key (optional)", color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(TodoCardRaised).padding(horizontal = 12.dp, vertical = 10.dp)) {
                BasicTextField(
                    value = typing, onValueChange = { typing = it.trim() }, singleLine = true,
                    textStyle = TextStyle(color = TodoText, fontSize = 14.sp), cursorBrush = SolidColor(TodoBlue),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    decorationBox = { field -> Box { if (typing.isEmpty()) Text(provider.keyHint, color = TodoMuted.copy(alpha = .7f), fontSize = 14.sp); field() } },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Box(Modifier.width(8.dp))
            if (typing.isBlank()) Action("Paste", TodoBlue) {
                typing = context.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
                    ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
            } else Text(
                "Save", color = OnAccent, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(TodoBlue)
                    .clickable { Ai.saveKey(context, provider, typing); typing = ""; changing = false }.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
        if (changing) Text("Cancel", color = TodoMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp).clickable { changing = false; typing = "" })
    }
}

/** The model, picked from the list the provider returns for this key (or typed in when it can't list them). */
@Composable
private fun ModelPicker(provider: AiProvider) {
    val context = LocalContext.current
    val version = Ai.version // key, address and model live in prefs; this state says when they change
    val hasKey = remember(version) { Ai.hasKey(context, provider) }
    val url = remember(version) { Ai.url(context, provider) }
    val ready = (hasKey || !provider.needsKey) && url.isNotBlank()
    var models by remember { mutableStateOf(Ai.cachedModels(context, provider)) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var typing by remember { mutableStateOf(false) }
    var typed by remember { mutableStateOf("") }
    val current = remember(version) { Ai.model(context, provider) }
    // Fetch the list when the key or address changes (debounced while an address is being typed).
    LaunchedEffect(ready, hasKey, url) {
        if (!ready) return@LaunchedEffect
        delay(600)
        loading = true; error = null
        runCatching { Ai.listModels(context, provider) }
            .onSuccess { ids ->
                models = ids; Ai.cacheModels(context, provider, ids)
                if (Ai.model(context, provider).isBlank() && ids.size == 1) Ai.setModel(context, provider, ids.first())
            }
            .onFailure { error = it.message ?: "Couldn't load the model list." }
        loading = false
    }
    val options = (models.ifEmpty { provider.fallbackModels } + listOfNotNull(current.takeIf { it.isNotBlank() })).distinct()
    Column {
        Picker(
            icon = ZenIcon.Sparkle, title = "Model", value = current, selected = current, options = options,
            placeholder = when {
                !ready -> if (url.isBlank()) "Add the address first" else "Add your key first"
                loading -> "Loading models…"
                else -> "Choose a model"
            },
            enabled = ready || options.isNotEmpty(),
            footer = { close ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Type a model ID…", color = TodoBlue, fontSize = 14.sp) },
                    onClick = { close(); typing = true; typed = current }
                )
            },
            onPick = { Ai.setModel(context, provider, it) }
        )
        if (typing) Row(Modifier.fillMaxWidth().padding(start = 52.dp, end = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(TodoCardRaised).padding(horizontal = 12.dp, vertical = 10.dp)) {
                BasicTextField(
                    value = typed, onValueChange = { typed = it }, singleLine = true,
                    textStyle = TextStyle(color = TodoText, fontSize = 14.sp), cursorBrush = SolidColor(TodoBlue),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    decorationBox = { field -> Box { if (typed.isEmpty()) Text("e.g. vendor/model-name", color = TodoMuted.copy(alpha = .7f), fontSize = 14.sp); field() } },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Box(Modifier.width(8.dp))
            Action("Use", TodoBlue) { if (typed.isNotBlank()) Ai.setModel(context, provider, typed); typing = false }
        }
        val status = when {
            loading -> "Loading the models this key can use…"
            error != null -> error + if (provider.fallbackModels.isNotEmpty()) " Showing the usual ones." else " You can type a model ID instead."
            ready && models.isNotEmpty() -> "${models.size} models available"
            else -> null
        }
        status?.let { Text(it, color = if (error != null) Danger else TodoMuted, fontSize = 12.sp, modifier = Modifier.padding(start = 52.dp, end = 16.dp, bottom = 12.dp)) }
    }
}

@Composable
private fun LocalSettings() {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val hardware by produceState<PhoneHardware?>(null, refresh) { value = withContext(Dispatchers.IO) { PhoneHardware.read(context) } }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        hardware?.let { hw ->
            SettingsSection("This phone") {
                Stat("Memory", String.format(Locale.US, "%.1f GB", hw.ramGb))
                Stat("Chip", hw.chip.ifBlank { "Unknown" })
                Stat("Free space", formatBytes(hw.freeBytes))
            }
        }
        Column {
            SettingsSection("Models") {
                LocalModels.all.forEachIndexed { i, model ->
                    if (i > 0) SettingsDivider()
                    ModelRow(model, hardware) { refresh++ }
                }
            }
            Note("Models come from Hugging Face's LiteRT community (Apache 2.0 licence). They download in the background, so you can leave this page; a big one is best on Wi-Fi.")
            Note("Already run models in another app, like Ollama in Termux? Choose Cloud › Provider › AI app on this phone to use it from Daymark.")
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = TodoText, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text(value, color = TodoMuted, fontSize = 14.sp)
    }
}

@Composable
private fun ModelRow(model: LocalModel, hardware: PhoneHardware?, onChanged: () -> Unit) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val status = remember(tick) { LocalModels.status(context, model) }
    // Follow a running download.
    LaunchedEffect(status is LocalModels.Status.Running) {
        while (status is LocalModels.Status.Running) { delay(700); tick++ }
    }
    val selected = Ai.localModelId == model.id
    val fits = hardware == null || hardware.ramGb >= model.minRamGb
    val recommended = hardware != null && LocalModels.recommended(hardware) == model
    val ready = status == LocalModels.Status.Ready
    Column(
        Modifier.fillMaxWidth().clickable(enabled = ready && !selected) { Ai.setLocalModel(context, model.id) }.padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(model.name, color = TodoText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(formatBytes(model.bytes), color = TodoMuted, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp).weight(1f))
            if (selected && ready) Glyph(ZenIcon.Check, TodoBlue, 18.dp)
        }
        Text(model.note, color = TodoMuted, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 2.dp))
        when {
            recommended -> Tag("Recommended for this phone", TodoBlue)
            !fits -> Tag("Needs more memory than this phone has", Danger)
        }
        when (status) {
            is LocalModels.Status.Running -> {
                val fraction = if (status.total > 0) status.done.toFloat() / status.total else 0f
                LinearProgressIndicator(progress = { fraction }, color = TodoBlue, trackColor = TodoCardRaised, modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(4.dp).clip(RoundedCornerShape(2.dp)))
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(status.waiting ?: "${formatBytes(status.done)} of ${formatBytes(status.total)}", color = TodoMuted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Action("Cancel", Danger) { LocalModels.cancelDownload(context, model); tick++ }
                }
            }
            LocalModels.Status.Ready -> Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!selected) Action("Use", TodoBlue) { Ai.setLocalModel(context, model.id) }
                Action("Delete", Danger) {
                    LocalModels.delete(context, model)
                    if (selected) Ai.setLocalModel(context, "")
                    tick++; onChanged()
                }
            }
            else -> Column {
                if (status is LocalModels.Status.Failed) Text(status.reason, color = Danger, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                val space = hardware?.freeBytes ?: Long.MAX_VALUE
                if (space < model.bytes + 300_000_000) Text("Not enough free space for this one.", color = Danger, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                else Row(Modifier.padding(top = 8.dp)) {
                    Action("Download", TodoBlue) {
                        LocalModels.startDownload(context, model)
                        if (Ai.localModelId.isBlank() || LocalModels.byId(Ai.localModelId)?.let { !LocalModels.isDownloaded(context, it) } != false) Ai.setLocalModel(context, model.id)
                        tick++
                    }
                }
            }
        }
    }
}

@Composable
private fun Tag(text: String, color: androidx.compose.ui.graphics.Color) =
    Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 6.dp))

@Composable
private fun Action(label: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) =
    Text(
        label, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(TodoCardRaised).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp)
    )

/** Opens a plain chat with whichever model is set up, to check it works (and see on-phone speed). */
@Composable
private fun TestRow() {
    var chatting by remember { mutableStateOf(false) }
    SettingsSection("Check") {
        SettingsRow(ZenIcon.Message, "Chat with the assistant", "Try the model you picked in a normal chat", onClick = { chatting = true })
    }
    if (chatting) AssistantChatSheet(note = null, onDismiss = { chatting = false })
}
