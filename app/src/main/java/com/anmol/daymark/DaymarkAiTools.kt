package com.anmol.daymark

import android.content.Context
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Outcome of executing one DayMark tool against a [BoardSnapshot]. */
internal data class DaymarkToolOutcome(
    val snapshot: BoardSnapshot,
    val mutated: Boolean,
    val message: String
)

/**
 * Pure-Kotlin DayMark read/write tool engine operating on [BoardSnapshot].
 * Never exposes or modifies locked private (`isPrivate == true`) cards.
 */
internal object DaymarkToolEngine {

    val toolDefs: List<AiToolDef> = listOf(
        AiToolDef(
            name = "daymark_list_items",
            displayLabel = "Read DayMark",
            description = "List or search DayMark tasks, events, habits, and non-private notes to inspect items or find their IDs before editing.",
            parametersHint = """{"kind":"all|task|event|habit|note","query":"","date":"YYYY-MM-DD","includeCompleted":false}"""
        ),
        AiToolDef(
            name = "daymark_create_task",
            displayLabel = "Create task",
            description = "Create a new task in DayMark To-dos.",
            parametersHint = """{"title":"string","details":"","dueDate":"YYYY-MM-DD","dueTime":"HH:MM","durationMinutes":0,"important":false,"folder":"Inbox","repeat":""}"""
        ),
        AiToolDef(
            name = "daymark_create_event",
            displayLabel = "Create event",
            description = "Create a new calendar event in DayMark.",
            parametersHint = """{"title":"string","date":"YYYY-MM-DD","startTime":"HH:MM","durationMinutes":30,"details":"","important":false,"repeat":""}"""
        ),
        AiToolDef(
            name = "daymark_update_item",
            displayLabel = "Update item",
            description = "Update a task, event, habit, or non-private note by id (or exact title). Pass empty string for dueDate or dueTime to clear.",
            parametersHint = """{"id":"string","title":"","details":"","dueDate":"YYYY-MM-DD","dueTime":"HH:MM","durationMinutes":30,"important":true}"""
        ),
        AiToolDef(
            name = "daymark_complete_task",
            displayLabel = "Complete task",
            description = "Mark a task completed (or reopen it with completed:false) by id or title.",
            parametersHint = """{"id":"string","completed":true}"""
        ),
        AiToolDef(
            name = "daymark_create_habit",
            displayLabel = "Create habit",
            description = "Create a new daily habit in DayMark.",
            parametersHint = """{"title":"string","time":"HH:MM","details":""}"""
        ),
        AiToolDef(
            name = "daymark_check_in_habit",
            displayLabel = "Check in habit",
            description = "Check in (or uncheck with done:false) a habit for today or a past date.",
            parametersHint = """{"id":"string","date":"YYYY-MM-DD","done":true}"""
        ),
        AiToolDef(
            name = "daymark_create_note",
            displayLabel = "Create note",
            description = "Create a new non-private note in DayMark Notes.",
            parametersHint = """{"title":"string","body":"markdown text","folder":"Inbox","pinned":false}"""
        ),
        AiToolDef(
            name = "daymark_delete_item",
            displayLabel = "Delete item",
            description = "Delete a non-private task, event, habit, or note by id or exact title.",
            parametersHint = """{"id":"string"}"""
        )
    )

    fun execute(
        snapshot: BoardSnapshot,
        toolName: String,
        argsJson: String,
        today: Long
    ): Result<DaymarkToolOutcome> = when (toolName) {
        "daymark_list_items" -> listItems(snapshot, argsJson, today)
        "daymark_create_task" -> createTask(snapshot, argsJson, today)
        "daymark_create_event" -> createEvent(snapshot, argsJson, today)
        "daymark_update_item" -> updateItem(snapshot, argsJson)
        "daymark_complete_task" -> completeTask(snapshot, argsJson, today)
        "daymark_create_habit" -> createHabit(snapshot, argsJson)
        "daymark_check_in_habit" -> checkInHabit(snapshot, argsJson, today)
        "daymark_create_note" -> createNote(snapshot, argsJson)
        "daymark_delete_item" -> deleteItem(snapshot, argsJson)
        else -> Result.failure(IllegalArgumentException("Unknown DayMark tool: $toolName"))
    }

    private fun listItems(snapshot: BoardSnapshot, argsJson: String, today: Long): Result<DaymarkToolOutcome> {
        val kindFilter = AiTools.extractJsonStringField(argsJson, "kind").trim().lowercase(Locale.ROOT)
        val query = AiTools.extractJsonStringField(argsJson, "query").trim().lowercase(Locale.ROOT)
        val dateStr = AiTools.extractJsonStringField(argsJson, "date").trim()
        val filterDay = if (dateStr.isNotEmpty()) parseDate(dateStr) else null
        val includeCompleted = AiTools.extractJsonBoolField(argsJson, "includeCompleted", false)

        val colNames = snapshot.columns.associate { it.id to it.name }
        val filtered = snapshot.cards.filter { card ->
            if (card.isPrivate || card.isNotebook || card.kind == CardKind.TIMER) return@filter false
            val matchesKind = when (kindFilter) {
                "", "all" -> true
                "task", "tasks", "todo", "todos" -> card.kind == CardKind.TASK
                "event", "events" -> card.kind == CardKind.EVENT
                "habit", "habits" -> card.kind == CardKind.HABIT
                "note", "notes" -> card.kind == CardKind.NOTE
                else -> true
            }
            if (!matchesKind) return@filter false
            if (!includeCompleted && card.kind == CardKind.TASK && card.completed) return@filter false
            if (filterDay != null) {
                val matchesDay = when (card.kind) {
                    CardKind.HABIT -> true
                    CardKind.EVENT -> card.occursOn(filterDay)
                    else -> card.dueDay == filterDay
                }
                if (!matchesDay) return@filter false
            }
            if (query.isNotEmpty()) {
                val hay = "${card.title}\n${card.details}".lowercase(Locale.ROOT)
                if (!hay.contains(query)) return@filter false
            }
            true
        }.take(40)

        val text = if (filtered.isEmpty()) {
            "(No matching DayMark items found.)"
        } else {
            filtered.joinToString("\n") { card ->
                buildString {
                    append("- id=").append(card.id)
                    append(" | kind=").append(card.kind.id)
                    append(" | title=").append(card.title)
                    card.dueDay?.let { append(" | date=").append(formatIsoDate(it)) }
                    card.dueMinute?.let { append(" | time=").append(format24h(it)) }
                    if (card.durationMinutes > 0) append(" | duration=").append(card.durationMinutes).append("m")
                    if (card.important) append(" | important")
                    if (card.kind == CardKind.TASK && card.completed) append(" | completed")
                    if (card.kind == CardKind.HABIT) {
                        append(if (card.checkedOn(today)) " | checked_today=yes" else " | checked_today=no")
                    }
                    colNames[card.columnId]?.takeIf { it.isNotBlank() }?.let { append(" | folder=").append(it) }
                }
            }
        }
        return Result.success(DaymarkToolOutcome(snapshot, mutated = false, message = text))
    }

    private fun createTask(snapshot: BoardSnapshot, argsJson: String, today: Long): Result<DaymarkToolOutcome> {
        val title = AiTools.extractJsonStringField(argsJson, "title").trim()
        if (title.isEmpty()) return Result.failure(IllegalArgumentException("Task title is required."))
        val details = AiTools.extractJsonStringField(argsJson, "details").trim()
        val dueDateStr = AiTools.extractJsonStringField(argsJson, "dueDate").trim()
        val dueDay = if (dueDateStr.isNotEmpty()) {
            parseDate(dueDateStr) ?: return Result.failure(IllegalArgumentException("Invalid dueDate \"$dueDateStr\". Use YYYY-MM-DD."))
        } else null
        val dueTimeStr = AiTools.extractJsonStringField(argsJson, "dueTime").trim()
        val dueMinute = if (dueTimeStr.isNotEmpty()) {
            parseTime(dueTimeStr) ?: return Result.failure(IllegalArgumentException("Invalid dueTime \"$dueTimeStr\". Use HH:MM (24h)."))
        } else null
        val duration = AiTools.extractJsonIntField(argsJson, "durationMinutes", 0).coerceIn(0, 720)
        val important = AiTools.extractJsonBoolField(argsJson, "important", false)
        val folderName = AiTools.extractJsonStringField(argsJson, "folder").trim()
        val repeatId = normalizeRepeat(AiTools.extractJsonStringField(argsJson, "repeat"))

        val targetPage = if (folderName.isNotEmpty()) {
            snapshot.todoPages.firstOrNull { it.name.equals(folderName, ignoreCase = true) }
        } else null
        val page = targetPage ?: snapshot.todoPages.firstOrNull { it.id == DEFAULT_TODO_PAGE_ID } ?: snapshot.todoPages.firstOrNull()
        val column = page?.let { p -> snapshot.columnsFor(p, Workspace.TODOS).firstOrNull() }
            ?: snapshot.columnsFor(Workspace.TODOS).firstOrNull()
            ?: BoardColumn(workspace = Workspace.TODOS, name = "Inbox", pageId = DEFAULT_TODO_PAGE_ID)

        val effectiveDueDay = dueDay ?: if (dueMinute != null || repeatId.isNotEmpty()) today else null
        val card = BoardCard(
            id = UUID.randomUUID().toString(),
            workspace = Workspace.TODOS,
            columnId = column.id,
            kind = CardKind.TASK,
            title = title,
            details = details,
            dueDay = effectiveDueDay,
            dueMinute = dueMinute,
            durationMinutes = duration,
            important = important,
            repeat = repeatId,
            repeatAnchor = if (repeatId.isNotEmpty()) effectiveDueDay else null
        )
        val nextColumns = if (snapshot.columns.any { it.id == column.id }) snapshot.columns else snapshot.columns + column
        val next = snapshot.copy(columns = nextColumns, cards = snapshot.cards + card)
        val summary = buildString {
            append("Created task \"${card.title}\" (id=${card.id})")
            card.dueDay?.let { append(" due ${formatIsoDate(it)}") }
            card.dueMinute?.let { append(" at ${format24h(it)}") }
            if (card.important) append(" [important]")
            append(" in ${page?.name ?: column.name}.")
        }
        return Result.success(DaymarkToolOutcome(next, mutated = true, message = summary))
    }

    private fun createEvent(snapshot: BoardSnapshot, argsJson: String, today: Long): Result<DaymarkToolOutcome> {
        val title = AiTools.extractJsonStringField(argsJson, "title").trim()
        if (title.isEmpty()) return Result.failure(IllegalArgumentException("Event title is required."))
        val dateStr = AiTools.extractJsonStringField(argsJson, "date").trim()
            .ifEmpty { AiTools.extractJsonStringField(argsJson, "dueDate").trim() }
        val eventDay = if (dateStr.isNotEmpty()) {
            parseDate(dateStr) ?: return Result.failure(IllegalArgumentException("Invalid date \"$dateStr\". Use YYYY-MM-DD."))
        } else today
        val timeStr = AiTools.extractJsonStringField(argsJson, "startTime").trim()
            .ifEmpty { AiTools.extractJsonStringField(argsJson, "dueTime").trim() }
        val startMinute = if (timeStr.isNotEmpty()) {
            parseTime(timeStr) ?: return Result.failure(IllegalArgumentException("Invalid startTime \"$timeStr\". Use HH:MM (24h)."))
        } else null
        val duration = AiTools.extractJsonIntField(argsJson, "durationMinutes", if (startMinute != null) 30 else 0).coerceIn(0, 720)
        val details = AiTools.extractJsonStringField(argsJson, "details").trim()
        val important = AiTools.extractJsonBoolField(argsJson, "important", false)
        val repeatId = normalizeRepeat(AiTools.extractJsonStringField(argsJson, "repeat"))

        val calCols = snapshot.columnsFor(Workspace.CALENDAR)
        val bucketName = when {
            eventDay < today -> "Past"
            eventDay == today -> "Today"
            eventDay <= today + 7 -> "This week"
            else -> "Later"
        }
        val column = calCols.firstOrNull { it.name.equals(bucketName, ignoreCase = true) }
            ?: calCols.firstOrNull()
            ?: BoardColumn(workspace = Workspace.CALENDAR, name = bucketName)

        val card = BoardCard(
            id = UUID.randomUUID().toString(),
            workspace = Workspace.CALENDAR,
            columnId = column.id,
            kind = CardKind.EVENT,
            title = title,
            details = details,
            dueDay = eventDay,
            dueMinute = startMinute,
            durationMinutes = duration,
            important = important,
            repeat = repeatId,
            repeatAnchor = if (repeatId.isNotEmpty()) eventDay else null
        )
        val nextColumns = if (snapshot.columns.any { it.id == column.id }) snapshot.columns else snapshot.columns + column
        val next = snapshot.copy(columns = nextColumns, cards = snapshot.cards + card)
        val summary = buildString {
            append("Created event \"${card.title}\" (id=${card.id}) on ${formatIsoDate(eventDay)}")
            startMinute?.let { append(" at ${format24h(it)}") }
            if (duration > 0) append(" (${duration} min)")
            append(".")
        }
        return Result.success(DaymarkToolOutcome(next, mutated = true, message = summary))
    }

    private fun updateItem(snapshot: BoardSnapshot, argsJson: String): Result<DaymarkToolOutcome> {
        val target = findEditableCard(snapshot, argsJson)
            ?: return Result.failure(IllegalArgumentException("Could not find a matching non-private item to update."))

        var updated = target
        if (AiTools.hasJsonField(argsJson, "title")) {
            val newTitle = AiTools.extractJsonStringField(argsJson, "title").trim()
            if (newTitle.isNotEmpty()) updated = updated.copy(title = newTitle)
        }
        if (AiTools.hasJsonField(argsJson, "details")) {
            updated = updated.copy(details = AiTools.extractJsonStringField(argsJson, "details"))
        }
        if (AiTools.hasJsonField(argsJson, "body") && target.kind == CardKind.NOTE) {
            updated = updated.copy(details = AiTools.extractJsonStringField(argsJson, "body"))
        }
        if (AiTools.hasJsonField(argsJson, "dueDate") || AiTools.hasJsonField(argsJson, "date")) {
            val key = if (AiTools.hasJsonField(argsJson, "dueDate")) "dueDate" else "date"
            val raw = AiTools.extractJsonStringField(argsJson, key).trim()
            updated = if (raw.isEmpty()) {
                updated.copy(dueDay = null)
            } else {
                val parsed = parseDate(raw) ?: return Result.failure(IllegalArgumentException("Invalid date \"$raw\". Use YYYY-MM-DD."))
                updated.copy(dueDay = parsed)
            }
        }
        if (AiTools.hasJsonField(argsJson, "dueTime") || AiTools.hasJsonField(argsJson, "startTime")) {
            val key = if (AiTools.hasJsonField(argsJson, "dueTime")) "dueTime" else "startTime"
            val raw = AiTools.extractJsonStringField(argsJson, key).trim()
            updated = if (raw.isEmpty()) {
                updated.copy(dueMinute = null)
            } else {
                val parsed = parseTime(raw) ?: return Result.failure(IllegalArgumentException("Invalid time \"$raw\". Use HH:MM (24h)."))
                updated.copy(dueMinute = parsed)
            }
        }
        if (AiTools.hasJsonField(argsJson, "durationMinutes")) {
            updated = updated.copy(durationMinutes = AiTools.extractJsonIntField(argsJson, "durationMinutes", updated.durationMinutes).coerceIn(0, 720))
        }
        if (AiTools.hasJsonField(argsJson, "important")) {
            updated = updated.copy(important = AiTools.extractJsonBoolField(argsJson, "important", updated.important))
        }

        val next = snapshot.copy(cards = snapshot.cards.map { if (it.id == target.id) updated else it })
        return Result.success(
            DaymarkToolOutcome(
                next,
                mutated = updated != target,
                message = "Updated ${updated.kind.id} \"${updated.title}\" (id=${updated.id})."
            )
        )
    }

    private fun completeTask(snapshot: BoardSnapshot, argsJson: String, today: Long): Result<DaymarkToolOutcome> {
        val target = findEditableCard(snapshot, argsJson, preferredKind = CardKind.TASK)
            ?: return Result.failure(IllegalArgumentException("Could not find a matching task."))
        if (target.kind != CardKind.TASK) {
            return Result.failure(IllegalArgumentException("\"${target.title}\" is a ${target.kind.id}, not a task."))
        }
        val completed = AiTools.extractJsonBoolField(argsJson, "completed", true)
        val next = if (completed) snapshot.completeCard(target.id, today) else snapshot.reopenCard(target.id)
        val verb = if (completed) "Completed" else "Reopened"
        return Result.success(
            DaymarkToolOutcome(
                next,
                mutated = next != snapshot,
                message = "$verb task \"${target.title}\" (id=${target.id})."
            )
        )
    }

    private fun createHabit(snapshot: BoardSnapshot, argsJson: String): Result<DaymarkToolOutcome> {
        val title = AiTools.extractJsonStringField(argsJson, "title").trim()
        if (title.isEmpty()) return Result.failure(IllegalArgumentException("Habit title is required."))
        val details = AiTools.extractJsonStringField(argsJson, "details").trim()
        val timeStr = AiTools.extractJsonStringField(argsJson, "time").trim()
        val minute = if (timeStr.isNotEmpty()) {
            parseTime(timeStr) ?: return Result.failure(IllegalArgumentException("Invalid time \"$timeStr\". Use HH:MM (24h)."))
        } else null

        val trackCols = snapshot.columnsFor(Workspace.TRACK)
        val column = trackCols.firstOrNull { it.name.equals("Habits", ignoreCase = true) }
            ?: trackCols.firstOrNull()
            ?: BoardColumn(workspace = Workspace.TRACK, name = "Habits")
        val existingHabits = snapshot.cards.filter { it.kind == CardKind.HABIT }
        val usedColors = existingHabits.map { if (it.habitColor >= 0) it.habitColor else 0 }.toSet()
        val color = (0 until 8).firstOrNull { it !in usedColors } ?: (existingHabits.size % 8)

        val card = BoardCard(
            id = UUID.randomUUID().toString(),
            workspace = Workspace.TRACK,
            columnId = column.id,
            kind = CardKind.HABIT,
            title = title,
            details = details,
            dueMinute = minute,
            habitColor = color
        )
        val nextColumns = if (snapshot.columns.any { it.id == column.id }) snapshot.columns else snapshot.columns + column
        val next = snapshot.copy(columns = nextColumns, cards = snapshot.cards + card)
        val timePart = minute?.let { " at ${format24h(it)}" }.orEmpty()
        return Result.success(DaymarkToolOutcome(next, mutated = true, message = "Created habit \"${card.title}\"$timePart (id=${card.id})."))
    }

    private fun checkInHabit(snapshot: BoardSnapshot, argsJson: String, today: Long): Result<DaymarkToolOutcome> {
        val target = findEditableCard(snapshot, argsJson, preferredKind = CardKind.HABIT)
            ?: return Result.failure(IllegalArgumentException("Could not find a matching habit."))
        if (target.kind != CardKind.HABIT) {
            return Result.failure(IllegalArgumentException("\"${target.title}\" is a ${target.kind.id}, not a habit."))
        }
        val dateStr = AiTools.extractJsonStringField(argsJson, "date").trim()
        val day = if (dateStr.isNotEmpty()) {
            parseDate(dateStr) ?: return Result.failure(IllegalArgumentException("Invalid date \"$dateStr\". Use YYYY-MM-DD."))
        } else today
        if (day > today) return Result.failure(IllegalArgumentException("Cannot check in a habit for a future date."))
        val done = AiTools.extractJsonBoolField(argsJson, "done", true)
        val alreadyChecked = target.checkedOn(day)
        val next = if (done != alreadyChecked) snapshot.toggleCheckIn(target.id, day, today) else snapshot
        val state = if (done) "Checked in" else "Unchecked"
        return Result.success(
            DaymarkToolOutcome(
                next,
                mutated = next != snapshot,
                message = "$state habit \"${target.title}\" for ${formatIsoDate(day)}."
            )
        )
    }

    private fun createNote(snapshot: BoardSnapshot, argsJson: String): Result<DaymarkToolOutcome> {
        val title = AiTools.extractJsonStringField(argsJson, "title").trim()
        val body = AiTools.extractJsonStringField(argsJson, "body")
            .ifBlank { AiTools.extractJsonStringField(argsJson, "details") }
            .trim()
        if (title.isEmpty() && body.isEmpty()) {
            return Result.failure(IllegalArgumentException("Note title or body is required."))
        }
        val folderName = AiTools.extractJsonStringField(argsJson, "folder").trim()
        val pinned = AiTools.extractJsonBoolField(argsJson, "pinned", false)

        val targetPage = if (folderName.isNotEmpty()) {
            snapshot.notesPages.firstOrNull { it.name.equals(folderName, ignoreCase = true) && it.id != DEFAULT_SAVED_PAGE_ID }
        } else null
        val page = targetPage ?: snapshot.notesPages.firstOrNull { it.id == DEFAULT_NOTES_PAGE_ID } ?: snapshot.notesPages.firstOrNull()
        val column = page?.let { p -> snapshot.columnsFor(p, Workspace.NOTES).firstOrNull() }
            ?: snapshot.columnsFor(Workspace.NOTES).firstOrNull()
            ?: BoardColumn(workspace = Workspace.NOTES, name = "Inbox", pageId = DEFAULT_NOTES_PAGE_ID)

        val card = BoardCard(
            id = UUID.randomUUID().toString(),
            workspace = Workspace.NOTES,
            columnId = column.id,
            kind = CardKind.NOTE,
            title = title.ifBlank { body.lineSequence().firstOrNull()?.take(48).orEmpty() },
            details = body,
            pinned = pinned,
            isPrivate = false
        )
        val nextColumns = if (snapshot.columns.any { it.id == column.id }) snapshot.columns else snapshot.columns + column
        val next = snapshot.copy(columns = nextColumns, cards = snapshot.cards + card)
        return Result.success(
            DaymarkToolOutcome(
                next,
                mutated = true,
                message = "Created note \"${card.title}\" (id=${card.id}) in ${page?.name ?: column.name}."
            )
        )
    }

    private fun deleteItem(snapshot: BoardSnapshot, argsJson: String): Result<DaymarkToolOutcome> {
        val target = findEditableCard(snapshot, argsJson)
            ?: return Result.failure(IllegalArgumentException("Could not find a matching non-private item to delete."))
        val next = snapshot.copy(cards = snapshot.cards.filterNot { it.id == target.id })
        return Result.success(
            DaymarkToolOutcome(
                next,
                mutated = true,
                message = "Deleted ${target.kind.id} \"${target.title}\" (id=${target.id})."
            )
        )
    }

    private fun findEditableCard(
        snapshot: BoardSnapshot,
        argsJson: String,
        preferredKind: CardKind? = null
    ): BoardCard? {
        val idOrTitle = AiTools.extractJsonStringField(argsJson, "id").trim()
            .ifEmpty { AiTools.extractJsonStringField(argsJson, "title").trim() }
        if (idOrTitle.isEmpty()) return null
        val candidates = snapshot.cards.filter { !it.isPrivate && !it.isNotebook && it.kind != CardKind.TIMER }
        candidates.firstOrNull { it.id == idOrTitle }?.let { return it }
        val exact = candidates.filter { it.title.equals(idOrTitle, ignoreCase = true) }
        if (exact.isNotEmpty()) {
            return preferredKind?.let { k -> exact.firstOrNull { it.kind == k } } ?: exact.first()
        }
        val partial = candidates.filter { it.title.contains(idOrTitle, ignoreCase = true) }
        if (partial.size == 1) return partial.first()
        if (preferredKind != null) {
            val typed = partial.filter { it.kind == preferredKind }
            if (typed.size == 1) return typed.first()
        }
        return null
    }

    private fun normalizeRepeat(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
        "daily", "day", "every day" -> Repeat.DAILY.id
        "weekdays", "weekday" -> Repeat.WEEKDAYS.id
        "weekly", "week", "every week" -> Repeat.WEEKLY.id
        "monthly", "month", "every month" -> Repeat.MONTHLY.id
        "yearly", "year", "annual" -> Repeat.YEARLY.id
        else -> ""
    }

    internal fun parseDate(raw: String): Long? =
        runCatching { LocalDate.parse(raw.trim(), DateTimeFormatter.ISO_LOCAL_DATE).toEpochDay() }.getOrNull()

    internal fun formatIsoDate(epochDay: Long): String =
        LocalDate.ofEpochDay(epochDay).format(DateTimeFormatter.ISO_LOCAL_DATE)

    internal fun parseTime(raw: String): Int? {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(raw.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59) return null
        return h * 60 + min
    }

    internal fun format24h(minute: Int): String =
        String.format(Locale.US, "%02d:%02d", (minute / 60).coerceIn(0, 23), (minute % 60).coerceIn(0, 59))
}

/** Android [BoardStore] bridge exposing [DaymarkToolEngine] to [AiTools]. */
internal object DaymarkAiTools {
    fun register(
        context: Context,
        defs: MutableList<AiToolDef>,
        handlers: MutableMap<String, suspend (String) -> Result<String>>
    ) {
        val appContext = context.applicationContext
        for (def in DaymarkToolEngine.toolDefs) {
            defs += def
            val toolName = def.name
            handlers[toolName] = { argsJson ->
                withContext(BoardStore.io) {
                    val store = BoardStore(appContext)
                    val current = store.load()
                    val today = LocalDate.now().toEpochDay()
                    DaymarkToolEngine.execute(current, toolName, argsJson, today).map { outcome ->
                        if (outcome.mutated) {
                            store.save(outcome.snapshot)
                            Reminders.externalEdits.value++
                            runCatching { WidgetActions.refreshAll(appContext) }
                        }
                        outcome.message
                    }
                }
            }
        }
    }
}
