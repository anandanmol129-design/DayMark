package com.anmol.daymark

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What a message in the assistant chat asked for. */
internal enum class NoteTask(val label: String, val icon: ZenIcon) {
    SUMMARY("Summarise", ZenIcon.Lines), TIDY("Tidy up", ZenIcon.Sparkle), ASK("Ask", ZenIcon.Message)
}

/** The note the assistant is about, and what it may do to it. Null in the plain chat from Settings. */
internal class NoteContext(
    /** The note's id, to keep a saved chat with it; null while the note is new and unsaved. */
    val id: String?,
    val title: String,
    val body: String,
    val transcript: String,
    val onAddSummary: (String) -> Unit,
    val onReplaceBody: (String) -> Unit
)

/**
 * Prompts and text handling for the assistant. The whole chat is one conversation: the note sits in the system prompt,
 * and every earlier message (summaries and tidy-ups included) is sent with each new one, so follow-ups make sense.
 * Pictures and attachments are swapped for numbered placeholders before a tidy-up, so a rewrite can never lose them.
 */
internal object NoteAssist {
    private val Keep = Regex("""\[\[keep (\d+)]]""")

    private const val FORMAT = "Notes are written in a small markdown: '# ', '## ' and '### ' headings, '- ' bullets, " +
        "'- [ ] ' and '- [x] ' checklist items, '1. ' numbered items, '> ' quotes and '|' tables. " +
        "There is no bold, italics or link syntax, so never use ** or _ or []()."

    private const val SUMMARY_RULES = "one plain sentence saying what it is about, then '- ' bullets with the key points, decisions and " +
        "anything to do (up to five for a short note, up to ten for a long one, covering the whole of it from start to end). " +
        "Use only what it says. No heading, no preamble."

    fun system(note: String?): String =
        if (note == null) "You are the assistant inside Daymark, a personal planner and notes app. Answer helpfully and briefly, in plain text. You can read and create or update the user's tasks, events, habits, and notes using your DayMark tools when asked. $FORMAT"
        else "You help the user with one of their notes in Daymark, a personal notes and planner app. Reply in the language the note is written in. " +
            "$FORMAT\nAnswer questions about the note briefly and plainly, using only what it says; if it doesn't say, tell them so. " +
            "You may explain or simplify parts of it, and when asked you can use your DayMark tools to create or update tasks, events, habits, or notes from it. You can see the whole conversation, including summaries and tidy-ups you wrote earlier." +
            "\n\n<note>\n$note\n</note>"

    /** What is sent for a button press; the chat shows only the button's label. */
    fun request(task: NoteTask, protectedBody: String? = null, partSummaries: List<String>? = null): String = when (task) {
        NoteTask.SUMMARY -> if (partSummaries == null) "Summarise this note: $SUMMARY_RULES"
            else "The note is long, so it was read in ${partSummaries.size} parts. Here are summaries of the parts, in order:\n\n" +
                partSummaries.mapIndexed { i, s -> "Part ${i + 1}:\n$s" }.joinToString("\n\n") +
                "\n\nUsing these, summarise the whole note: $SUMMARY_RULES"
        NoteTask.TIDY -> "Rewrite this note's body with clear structure using the markdown above: headings for sections, lists for lists, " +
            "checklist items for things to do. Keep every piece of information and the author's own wording; only fix obvious typos, " +
            "spacing and punctuation. Don't add, remove or summarise content and don't comment on it. Lines like [[keep 3]] stand for " +
            "pictures and files: copy each one exactly, on its own line, where it belongs. Reply with the body only: no title, no code " +
            "fences, no notes about what you changed.\n\n<body>\n$protectedBody\n</body>"
        NoteTask.ASK -> ""
    }

    /** A summary of one part of a long note, for [request] to combine. */
    fun partSystem(index: Int, count: Int) = "You summarise part ${index + 1} of $count of a long note (often a video transcript). " +
        "Write '- ' bullets with every key point, claim, example and decision in this part, in order. Plain text only, no preamble."

    /** The note as the model reads it: pictures and files become short labels. */
    fun readable(title: String, body: String, transcript: String): String = buildString {
        if (title.isNotBlank()) appendLine("Title: $title\n")
        NoteBlocks.parse(body).forEach { block ->
            appendLine(when (block.kind) {
                BlockKind.IMAGE -> "[picture]"
                BlockKind.FILE -> "[attached file: ${block.text}]"
                else -> NoteBlocks.serialize(listOf(block))
            })
        }
        if (transcript.isNotBlank()) append("\n\nVideo transcript:\n").append(transcript)
    }.trim()

    /** The body with each picture and file swapped for [[keep n]], plus the lines to put back. */
    fun protect(body: String): Pair<String, List<String>> {
        val kept = mutableListOf<String>()
        val blocks = NoteBlocks.parse(body).map { block ->
            if (block.kind == BlockKind.IMAGE || block.kind == BlockKind.FILE) {
                kept += NoteBlocks.serialize(listOf(block))
                NoteBlock(NoteBlocks.newId(), BlockKind.PARAGRAPH, "[[keep ${kept.size}]]")
            } else block
        }
        return NoteBlocks.serialize(blocks) to kept
    }

    /** Puts the protected lines back; any the model dropped are added at the end so nothing is ever lost. */
    fun restore(reply: String, kept: List<String>, title: String): String {
        val used = mutableSetOf<Int>()
        // The title is the note's own field; models like to repeat it as a heading at the top of the body.
        val lines = cleanReply(reply).lines().dropWhile { it.isBlank() }
        val first = lines.firstOrNull()?.let { NoteBlocks.classify(it) }
        val withoutTitle = if (title.isNotBlank() && first?.kind == BlockKind.HEADING && first.text.trim().equals(title.trim(), ignoreCase = true))
            lines.drop(1).dropWhile { it.isBlank() } else lines
        val body = Keep.replace(withoutTitle.joinToString("\n")) { m ->
            val n = m.groupValues[1].toInt()
            if (n in 1..kept.size && used.add(n)) kept[n - 1] else ""
        }
        val missing = kept.indices.filter { it + 1 !in used }.map { kept[it] }
        return (body.trimEnd() + missing.joinToString("") { "\n$it" }).trim()
    }

    /** Strips what models add despite being asked not to: code fences and bold markers. */
    fun cleanReply(reply: String): String = reply.trim()
        .removePrefix("```markdown").removePrefix("```md").removePrefix("```").removeSuffix("```")
        .replace("**", "").trim()

    /**
     * How many characters fit in one request, or null for no limit. A model on the phone has a small window; for cloud
     * models other than Claude (whose window is huge) a long note is read in parts, since many smaller models quietly
     * lose the middle of a long text.
     */
    fun budget(replyTokens: Int): Int? = when {
        Ai.mode == AiMode.LOCAL -> LocalModels.byId(Ai.localModelId)?.let { ((it.contextTokens - replyTokens - 600) * 3).coerceAtLeast(2000) }
        Ai.mode == AiMode.CLOUD && Ai.provider != AiProvider.ANTHROPIC -> 40_000
        else -> null
    }

    /** Splits [text] into parts of at most [size] characters, at paragraph or line breaks where possible. */
    fun parts(text: String, size: Int): List<String> {
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > size) {
            val cut = rest.lastIndexOf("\n\n", size).takeIf { it > size / 2 } ?: rest.lastIndexOf('\n', size).takeIf { it > size / 2 }
                ?: rest.lastIndexOf(' ', size).takeIf { it > size / 2 } ?: size
            out += rest.substring(0, cut).trim()
            rest = rest.substring(cut)
        }
        if (rest.isNotBlank()) out += rest.trim()
        return out
    }
}

/** One message and its reply in the assistant chat. [sent] is what went to the model when it differs from [question]. */
internal class Exchange(val task: NoteTask, val question: String, var sent: String = question) {
    var reply by mutableStateOf("")
    var done by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var status by mutableStateOf<AiStatus?>(null)
    var progress by mutableStateOf<String?>(null)
    var toolLabels by mutableStateOf<List<String>>(emptyList())
}

/** Chats saved with a note: one small JSON file per note in the app's private storage, never sent anywhere. */
internal object SavedChats {
    private fun file(context: android.content.Context, id: String) = java.io.File(java.io.File(context.filesDir, "ai-chats").apply { mkdirs() }, "$id.json")
    fun isSaved(context: android.content.Context, id: String) = file(context, id).exists()
    fun load(context: android.content.Context, id: String): List<Exchange> = runCatching {
        val a = org.json.JSONArray(file(context, id).readText())
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Exchange(NoteTask.valueOf(o.getString("task")), o.getString("question"), o.optString("sent", o.getString("question"))).apply {
                reply = o.getString("reply"); done = true
            }
        }
    }.getOrDefault(emptyList())
    fun save(context: android.content.Context, id: String, exchanges: List<Exchange>) {
        val a = org.json.JSONArray()
        exchanges.filter { it.done && it.error == null && it.reply.isNotBlank() }.forEach {
            a.put(org.json.JSONObject().put("task", it.task.name).put("question", it.question).put("sent", it.sent).put("reply", it.reply))
        }
        file(context, id).writeText(a.toString())
    }
    fun delete(context: android.content.Context, id: String) { file(context, id).delete() }
}

/**
 * The assistant chat. With a [note] it can summarise it (adding the summary to the note), tidy its formatting
 * (replacing the body, undoable in the editor) and answer questions about it, and the chat can be saved with the note.
 * Without one it is a plain chat, used in Settings to check the setup works.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantChatSheet(note: NoteContext?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exchanges = remember { mutableStateListOf<Exchange>().apply { note?.id?.let { addAll(SavedChats.load(context, it)) } } }
    var saved by remember { mutableStateOf(note?.id?.let { SavedChats.isSaved(context, it) } == true) }
    var question by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val working = job?.isActive == true
    val scroll = rememberScrollState()
    var trimmedNotice by remember { mutableStateOf(false) }
    val noteText = remember(note) { note?.let { NoteAssist.readable(it.title, it.body, it.transcript) } }

    fun persist() { if (saved) note?.id?.let { SavedChats.save(context, it, exchanges) } }

    /** Streams one request, showing it in [exchange] as it arrives. */
    suspend fun ask(exchange: Exchange, system: String, turns: List<AiTurn>, maxTokens: Int, effort: AiEffort): String {
        val buffer = StringBuilder()
        return Ai.stream(context, system, turns, maxTokens = maxTokens, effort = effort,
            onStatus = { st -> scope.launch(Dispatchers.Main) { exchange.status = st } }) { piece ->
            synchronized(buffer) { buffer.append(piece) }
            scope.launch(Dispatchers.Main) { exchange.reply = synchronized(buffer) { buffer.toString() } }
        }
    }

    fun run(task: NoteTask, asked: String = "") {
        if (working) return
        val exchange = Exchange(task, if (task == NoteTask.ASK) asked else task.label)
        val history = exchanges.filter { it.done && it.error == null && it.reply.isNotBlank() }
            .flatMap { listOf(AiTurn(true, it.sent), AiTurn(false, it.reply)) }
        exchanges += exchange
        Ai.problem(context)?.let { exchange.error = it; exchange.done = true; return }
        val replyTokens = if (task == NoteTask.TIDY) 4000 else 1500
        val budget = NoteAssist.budget(replyTokens)
        val protected = if (task == NoteTask.TIDY && note != null) NoteAssist.protect(note.body) else null
        job = scope.launch {
            runCatching {
                var system = NoteAssist.system(noteText)
                var request = if (task == NoteTask.ASK) asked else NoteAssist.request(task, protected?.first)
                // A note longer than the model can read well: summaries are made part by part, then joined;
                // other requests read as much of the note as fits.
                if (noteText != null && budget != null && noteText.length + history.sumOf { it.text.length } > budget) {
                    if (task == NoteTask.SUMMARY) {
                        val pieces = NoteAssist.parts(noteText, budget)
                        val summaries = pieces.mapIndexed { i, part ->
                            exchange.progress = "Reading part ${i + 1} of ${pieces.size}…"
                            exchange.reply = ""
                            NoteAssist.cleanReply(ask(exchange, NoteAssist.partSystem(i, pieces.size), listOf(AiTurn(true, part)), 900, AiEffort.LOW))
                        }
                        exchange.progress = "Putting the ${pieces.size} parts together…"
                        exchange.reply = ""
                        system = NoteAssist.system(null) + "\nYou are summarising one of the user's notes."
                        request = NoteAssist.request(task, partSummaries = summaries)
                    } else {
                        system = NoteAssist.system(noteText.take((budget - history.sumOf { it.text.length }).coerceAtLeast(2000)))
                        trimmedNotice = true
                    }
                }
                exchange.sent = request
                if (task == NoteTask.ASK) {
                    val (tools, executor) = AiTools.resolveForAssistant(context)
                    val runResult = AiTools.runWithTools(
                        context = context,
                        tools = tools,
                        executor = executor,
                        baseSystemPrompt = system,
                        turns = history + AiTurn(true, request),
                        maxTokens = replyTokens,
                        effort = AiEffort.MEDIUM,
                        onStatus = { st -> scope.launch(Dispatchers.Main) { exchange.status = st } },
                        onToolActivity = { act -> scope.launch(Dispatchers.Main) { exchange.progress = act } },
                        onStreamVisible = { vis -> scope.launch(Dispatchers.Main) { exchange.reply = vis } }
                    )
                    exchange.toolLabels = runResult.toolLogs.map { it.label }.distinct()
                    runResult.finalReply
                } else {
                    ask(exchange, system, history + AiTurn(true, request), replyTokens, if (task == NoteTask.SUMMARY) AiEffort.LOW else AiEffort.MEDIUM)
                }
            }.onSuccess { full ->
                // Keep what was really sent for a part-by-part summary short in the history: the label stands in for it.
                if (exchange.sent.length > 4000 && task == NoteTask.SUMMARY) exchange.sent = "Summarise this note."
                exchange.reply = if (task == NoteTask.TIDY && protected != null && note != null) NoteAssist.restore(full, protected.second, note.title) else NoteAssist.cleanReply(full)
                if (exchange.reply.isBlank()) exchange.error = "No reply came back. Try again."
            }.onFailure {
                exchange.error = if (it is kotlinx.coroutines.CancellationException) "Stopped." else it.message ?: "Something went wrong."
            }
            // A stopped or failed reply keeps no "loading…" or "reading…" line ticking on.
            if (exchange.status !is AiStatus.Done) exchange.status = null
            exchange.progress = null
            exchange.done = true
            job = null
            persist()
        }
    }
    LaunchedEffect(exchanges.size, exchanges.lastOrNull()?.reply?.length) { scroll.animateScrollTo(scroll.maxValue) }
    // Keep the newest message in view when the keyboard opens and the chat gets shorter.
    val imeBottom = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current)
    LaunchedEffect(imeBottom) { scroll.scrollTo(scroll.maxValue) }

    ModalBottomSheet(
        onDismissRequest = { job?.cancel(); onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        containerColor = GlassSheet.copy(alpha = 1f),
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        // A fixed height with the messages taking what's left, so the keyboard shrinks the chat instead of covering the box.
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).imePadding().navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 18.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(ZenIcon.Sparkle, TodoBlue, 20.dp)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(if (note == null) "Chat" else "Assistant", color = TodoText, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(Ai.sourceLabel(context), color = TodoMuted, fontSize = 12.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                if (note?.id != null) {
                    if (!saved) ReplyAction("Save chat", ZenIcon.Check, enabled = exchanges.any { it.done && it.error == null }) {
                        saved = true; persist()
                    } else {
                        Text("Saved", color = TodoMuted, fontSize = 13.sp, modifier = Modifier.padding(end = 4.dp))
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).clickable(enabled = !working) {
                                SavedChats.delete(context, note.id); saved = false; exchanges.clear()
                            }.semantics { contentDescription = "Delete saved chat" },
                            contentAlignment = Alignment.Center
                        ) { Glyph(ZenIcon.Trash, TodoMuted, 18.dp) }
                    }
                }
                Box(Modifier.size(40.dp).clip(CircleShape).clickable { job?.cancel(); onDismiss() }.semantics { contentDescription = "Close" }, contentAlignment = Alignment.Center) {
                    Glyph(ZenIcon.Close, TodoMuted, 20.dp)
                }
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(horizontal = 20.dp)) {
                if (exchanges.isEmpty()) Text(
                    when {
                        note == null -> "Ask anything to check the assistant works. Replies stream in as they're written."
                        else -> "Summarise this note, tidy its formatting, or ask anything about it." +
                            (if (note.transcript.isNotBlank()) " The video's transcript is included." else "") +
                            (if (note.id != null) " Save the chat to keep it with the note." else "")
                    },
                    color = TodoMuted, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                )
                exchanges.forEach { exchange -> ExchangeView(exchange, working, note) }
                if (trimmedNotice) Text(
                    "This note is longer than the model can read at once, so only its first part was used for that answer. Summarise reads it all, part by part.",
                    color = TodoMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp)
                )
                Box(Modifier.height(12.dp))
            }
            if (note != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TaskTile(NoteTask.SUMMARY, enabled = !working) { run(NoteTask.SUMMARY) }
                TaskTile(NoteTask.TIDY, enabled = !working) { run(NoteTask.TIDY) }
            }
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).clip(RoundedCornerShape(22.dp)).background(TodoCard).padding(horizontal = 16.dp, vertical = 12.dp)) {
                    BasicTextField(
                        value = question,
                        onValueChange = { question = it },
                        textStyle = TextStyle(color = TodoText, fontSize = 15.sp),
                        cursorBrush = SolidColor(TodoBlue),
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { if (question.isNotBlank() && !working) { run(NoteTask.ASK, question.trim()); question = "" } }),
                        decorationBox = { field -> Box { if (question.isEmpty()) Text(if (note == null) "Message the assistant…" else "Ask about this note…", color = TodoMuted, fontSize = 15.sp); field() } },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val canSend = question.isNotBlank() && !working
                Box(
                    Modifier.padding(start = 10.dp).size(46.dp).clip(CircleShape)
                        .background(if (working || canSend) TodoBlue else TodoCardRaised)
                        .clickable(enabled = working || canSend) {
                            if (working) job?.cancel() else { run(NoteTask.ASK, question.trim()); question = "" }
                        }
                        .semantics { contentDescription = if (working) "Stop" else "Send" },
                    contentAlignment = Alignment.Center
                ) { Glyph(if (working) ZenIcon.Stop else ZenIcon.ArrowUp, if (working || canSend) OnAccent else TodoMuted, 20.dp) }
            }
        }
    }
}

@Composable
private fun RowScope.TaskTile(task: NoteTask, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(TodoCard).clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(task.icon, if (enabled) TodoBlue else TodoMuted, 18.dp)
        Text(task.label, color = if (enabled) TodoText else TodoMuted, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun ExchangeView(exchange: Exchange, working: Boolean, note: NoteContext?) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Text(
            exchange.question, color = TodoMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            modifier = if (exchange.task == NoteTask.ASK) Modifier.align(Alignment.End).clip(RoundedCornerShape(16.dp)).background(TodoCardRaised).padding(horizontal = 12.dp, vertical = 8.dp) else Modifier
        )
        exchange.progress?.let { Text(it, color = TodoBlue, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        if (exchange.toolLabels.isNotEmpty()) {
            Text(
                "Used: " + exchange.toolLabels.joinToString(" · "),
                color = TodoBlue,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
        if (exchange.reply.isNotBlank()) SelectionContainer { AiMarkdown(exchange.reply, Modifier.padding(top = 8.dp)) }
        else if (!exchange.done && exchange.status == null && exchange.progress == null) Text("Thinking…", color = TodoMuted, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
        if (Ai.mode == AiMode.LOCAL) AiStatusLine(exchange.status, Modifier.padding(top = 8.dp))
        exchange.error?.let { Text(it, color = Danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        if (exchange.done && exchange.error == null && exchange.reply.isNotBlank()) Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (note != null) when (exchange.task) {
                NoteTask.SUMMARY -> ReplyAction("Add to note", ZenIcon.Plus, enabled = !working) { note.onAddSummary(exchange.reply) }
                NoteTask.TIDY -> ReplyAction("Replace note", ZenIcon.Check, enabled = !working) { note.onReplaceBody(exchange.reply) }
                NoteTask.ASK -> Unit
            }
            ReplyAction("Copy", ZenIcon.Note) {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Daymark", exchange.reply))
            }
        }
    }
}

@Composable
private fun ReplyAction(label: String, icon: ZenIcon, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(if (enabled) GlassAccent else TodoCard).clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(icon, TodoText, 15.dp)
        Text(label, color = TodoText, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 6.dp))
    }
}

/** A reply drawn with the note's own line markers: headings, bullets, checklist items, numbers and quotes. */
@Composable
internal fun AiMarkdown(text: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        text.lines().forEach { raw ->
            val line = raw.trimEnd()
            val block = NoteBlocks.classify(line)
            when (block.kind) {
                BlockKind.HEADING -> if (block.level >= 3) {
                    Text(
                        Markdown.styled(block.text),
                        color = TodoBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.8.sp,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                    )
                } else {
                    Text(
                        Markdown.styled(block.text),
                        color = TodoText,
                        fontSize = (18 - block.level).sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                    )
                }
                BlockKind.BULLET, BlockKind.CHECK, BlockKind.NUMBERED -> Row {
                    val mark = when (block.kind) { BlockKind.CHECK -> if (block.checked) "☑" else "☐"; BlockKind.NUMBERED -> block.prefix.trim(); else -> "•" }
                    Text(mark, color = TodoBlue, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.padding(start = (block.prefix.takeWhile { it == ' ' }.length * 6).dp, end = 8.dp))
                    Text(Markdown.styled(block.text), color = TodoText, fontSize = 15.sp, lineHeight = 21.sp)
                }
                BlockKind.QUOTE -> Row {
                    Box(Modifier.padding(end = 10.dp).size(width = 3.dp, height = 20.dp).background(TodoBlue))
                    Text(Markdown.styled(block.text), color = TodoMuted, fontSize = 15.sp, lineHeight = 21.sp)
                }
                BlockKind.IMAGE -> Text("[Picture]", color = TodoMuted, fontSize = 14.sp)
                BlockKind.FILE -> Text("[File: ${block.text}]", color = TodoMuted, fontSize = 14.sp)
                BlockKind.DIVIDER -> Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(1.dp).background(TodoBorder))
                else -> if (line.isNotBlank()) Text(Markdown.styled(line.trim()), color = TodoText, fontSize = 15.sp, lineHeight = 21.sp)
            }
        }
    }
}

/**
 * One quiet line under a reply from an on-phone model: what it's doing (loading, reading, writing with its speed),
 * then how it went (backend, load time, time to first token, prompt and reply speed).
 */
@Composable
internal fun AiStatusLine(status: AiStatus?, modifier: Modifier = Modifier) {
    status ?: return
    // Count the seconds up while it loads or reads, when nothing else on screen moves.
    var now by remember { mutableStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(status) {
        while (status is AiStatus.Loading || status is AiStatus.Reading) {
            now = android.os.SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(100)
        }
    }
    fun secs(ms: Long) = String.format(java.util.Locale.US, "%.1f s", ms / 1000.0)
    fun rate(r: Double) = String.format(java.util.Locale.US, if (r >= 100) "%.0f tok/s" else "%.1f tok/s", r)
    val text = when (status) {
        is AiStatus.Loading -> (if (status.retry) "GPU didn't work here, loading on the CPU… " else "Loading ${status.model} on the ${status.backend}… ") + secs(now - status.since)
        is AiStatus.Reading -> "Reading about ${status.approxTokens} tokens… " + secs(now - status.since)
        is AiStatus.Writing -> "Writing · ${status.tokens} tokens" + if (status.tokensPerSecond > 0) " · " + rate(status.tokensPerSecond) else ""
        is AiStatus.Done -> with(status.stats) {
            listOfNotNull(
                backend,
                loadMs?.let { "loaded in " + secs(it) },
                "first token " + secs(firstTokenMs),
                promptTokens?.let { p -> "read $p tokens" + (prefillPerSecond?.let { " at " + rate(it) } ?: "") },
                "wrote $replyTokens" + if (replyTokens > 1) " at " + rate(decodePerSecond) else ""
            ).joinToString(" · ")
        }
    }
    val live = status !is AiStatus.Done
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (live) {
            val pulse by androidx.compose.animation.core.rememberInfiniteTransition(label = "aiPulse").animateFloat(
                .3f, 1f, androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(600), androidx.compose.animation.core.RepeatMode.Reverse), label = "aiPulseAlpha"
            )
            Box(Modifier.padding(end = 8.dp).size(7.dp).clip(CircleShape).background(TodoBlue.copy(alpha = pulse)))
        }
        Text(text, color = TodoMuted, fontSize = 12.sp, lineHeight = 16.sp)
    }
}
