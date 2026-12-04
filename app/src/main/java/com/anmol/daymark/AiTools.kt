package com.anmol.daymark

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Tool metadata exposed to Daymark's provider-agnostic widget chat runner. */
internal data class AiToolDef(
    val name: String,
    val displayLabel: String,
    val description: String,
    val parametersHint: String
)

/** Parsed `<tool_call>` invocation emitted by the model. */
internal data class AiToolCall(
    val name: String,
    val argumentsJson: String
)

/** Record of one executed tool call attached to an assistant reply. */
internal data class AiToolLog(
    val toolName: String,
    val label: String,
    val ok: Boolean
)

/** Result of running a talkable widget chat turn with optional multi-round tool calls. */
internal data class AiToolRunResult(
    val finalReply: String,
    val toolLogs: List<AiToolLog>
)

/**
 * Unified tool registry and multi-round `<tool_call>` runner bridging built-in Gmail OAuth tools
 * and discovered MCP server tools across all AI providers (Anthropic, OpenRouter, Gemini, OpenAI, Local).
 */
internal object AiTools {
    private const val MAX_MCP_TOOLS = 24
    private const val MAX_CALLS_PER_ROUND = 4
    private const val MAX_TOOL_RESULT_CHARS = 6000

    private val TOOL_CALL_PATTERN = Regex("(?is)<tool_call\\b[^>]*>(.*?)</tool_call>")
    private val UNCLOSED_TOOL_CALL_START = Regex("(?is)<tool_call\\b")

    /** Resolves enabled DayMark, Gmail, and MCP tools and an executor for [spec]. */
    fun resolveForWidget(
        context: Context,
        spec: TodayWidgetSpec
    ): Pair<List<AiToolDef>, suspend (AiToolCall) -> Result<String>> {
        val defs = mutableListOf<AiToolDef>()
        val handlers = LinkedHashMap<String, suspend (String) -> Result<String>>()

        DaymarkAiTools.register(context, defs, handlers)

        if (spec.includeGmail && GmailConnector.isConnected(context)) {
            defs += AiToolDef(
                name = "gmail_search",
                displayLabel = "Gmail search",
                description = "Search the user's Gmail inbox using Gmail query syntax (e.g. from:alice, is:unread, newer_than:7d).",
                parametersHint = """{"query":"string","maxResults":10}"""
            )
            handlers["gmail_search"] = { argsJson ->
                val query = extractJsonStringField(argsJson, "query").ifBlank { "newer_than:7d" }
                val maxResults = extractJsonIntField(argsJson, "maxResults", 10).coerceIn(1, 20)
                GmailConnector.searchMessages(context, query = query, maxResults = maxResults).map { items ->
                    if (items.isEmpty()) {
                        "(No Gmail messages matched \"$query\".)"
                    } else {
                        items.joinToString("\n\n") { m ->
                            buildString {
                                if (m.unread) append("[UNREAD] ")
                                append("id=").append(m.id)
                                if (m.from.isNotBlank()) append(" | from=").append(m.from)
                                append(" | subject=").append(m.subject)
                                if (m.date.isNotBlank()) append(" | date=").append(m.date)
                                if (m.snippet.isNotBlank()) append("\n  ").append(m.snippet)
                            }
                        }
                    }
                }
            }

            defs += AiToolDef(
                name = "gmail_read",
                displayLabel = "Gmail message",
                description = "Read the full body of a single email by messageId (from inbox context or gmail_search).",
                parametersHint = """{"messageId":"string"}"""
            )
            handlers["gmail_read"] = { argsJson ->
                val messageId = extractJsonStringField(argsJson, "messageId")
                    .ifBlank { extractJsonStringField(argsJson, "id") }
                GmailConnector.readMessage(context, messageId = messageId).map { detail ->
                    buildString {
                        appendLine("From: ${detail.from}")
                        if (detail.to.isNotBlank()) appendLine("To: ${detail.to}")
                        appendLine("Subject: ${detail.subject}")
                        if (detail.date.isNotBlank()) appendLine("Date: ${detail.date}")
                        appendLine()
                        append(detail.body)
                    }
                }
            }

            defs += AiToolDef(
                name = "gmail_labels",
                displayLabel = "Gmail labels",
                description = "List available Gmail labels in the connected account.",
                parametersHint = """{}"""
            )
            handlers["gmail_labels"] = {
                GmailConnector.listLabels(context).map { labels ->
                    if (labels.isEmpty()) "(No labels found.)" else labels.joinToString(", ")
                }
            }
        }

        if (spec.mcpServerIds.isNotEmpty()) {
            val selectedIds = spec.mcpServerIds.toSet()
            val servers = McpStore.list(context).filter { it.enabled && it.id in selectedIds }
            var mcpCount = 0
            for (server in servers) {
                if (mcpCount >= MAX_MCP_TOOLS) break
                val serverSlug = McpProtocol.sanitizeSlug(server.name)
                for (tool in server.cachedTools) {
                    if (mcpCount >= MAX_MCP_TOOLS) break
                    val baseName = "mcp__${serverSlug}__${McpProtocol.sanitizeSlug(tool.name)}"
                    var uniqueName = baseName
                    var suffix = 2
                    while (uniqueName in handlers) {
                        uniqueName = "${baseName}_$suffix"
                        suffix++
                    }
                    val capturedServer = server
                    val capturedToolName = tool.name
                    val hint = tool.inputSchemaJson.takeIf { it.length <= 280 } ?: "{}"
                    defs += AiToolDef(
                        name = uniqueName,
                        displayLabel = "${server.name}: ${tool.name}",
                        description = tool.description.ifBlank { "Run ${tool.name} on ${server.name}." },
                        parametersHint = hint
                    )
                    handlers[uniqueName] = { argsJson ->
                        McpClient.callTool(context, capturedServer, capturedToolName, argsJson)
                    }
                    mcpCount++
                }
            }
        }

        val executor: suspend (AiToolCall) -> Result<String> = { call ->
            val handler = handlers[call.name]
            if (handler == null) {
                Result.failure(IllegalArgumentException("Unknown or disabled tool: ${call.name}"))
            } else {
                withContext(Dispatchers.IO) { handler(call.argumentsJson) }
            }
        }
        return defs to executor
    }

    /** Resolves built-in DayMark read/write tools for the general and note assistant chat. */
    fun resolveForAssistant(
        context: Context
    ): Pair<List<AiToolDef>, suspend (AiToolCall) -> Result<String>> {
        val defs = mutableListOf<AiToolDef>()
        val handlers = LinkedHashMap<String, suspend (String) -> Result<String>>()
        DaymarkAiTools.register(context, defs, handlers)
        val executor: suspend (AiToolCall) -> Result<String> = { call ->
            val handler = handlers[call.name]
            if (handler == null) {
                Result.failure(IllegalArgumentException("Unknown or disabled tool: ${call.name}"))
            } else {
                withContext(Dispatchers.IO) { handler(call.argumentsJson) }
            }
        }
        return defs to executor
    }

    /**
     * Runs a talkable widget chat turn, automatically looping up to [maxRounds] when the model
     * requests tools via `<tool_call>...</tool_call>`.
     */
    suspend fun runChatWithTools(
        context: Context,
        spec: TodayWidgetSpec,
        baseSystemPrompt: String,
        turns: List<AiTurn>,
        maxTokens: Int = 2500,
        effort: AiEffort = AiEffort.MEDIUM,
        maxRounds: Int = 4,
        onStatus: (AiStatus) -> Unit = {},
        onToolActivity: (String?) -> Unit = {},
        onStreamVisible: (String) -> Unit = {}
    ): AiToolRunResult {
        val (tools, executor) = resolveForWidget(context, spec)
        return runWithTools(
            context = context,
            tools = tools,
            executor = executor,
            baseSystemPrompt = baseSystemPrompt,
            turns = turns,
            maxTokens = maxTokens,
            effort = effort,
            maxRounds = maxRounds,
            onStatus = onStatus,
            onToolActivity = onToolActivity,
            onStreamVisible = onStreamVisible
        )
    }

    /** Runs a multi-round `<tool_call>` chat turn with an explicit toolset and executor. */
    suspend fun runWithTools(
        context: Context,
        tools: List<AiToolDef>,
        executor: suspend (AiToolCall) -> Result<String>,
        baseSystemPrompt: String,
        turns: List<AiTurn>,
        maxTokens: Int = 2500,
        effort: AiEffort = AiEffort.MEDIUM,
        maxRounds: Int = 4,
        onStatus: (AiStatus) -> Unit = {},
        onToolActivity: (String?) -> Unit = {},
        onStreamVisible: (String) -> Unit = {}
    ): AiToolRunResult {
        if (tools.isEmpty()) {
            val streamBuf = StringBuilder()
            val reply = Ai.stream(
                context = context,
                system = baseSystemPrompt,
                turns = turns,
                maxTokens = maxTokens,
                effort = effort,
                onStatus = onStatus
            ) { piece ->
                val raw = synchronized(streamBuf) {
                    streamBuf.append(piece)
                    streamBuf.toString()
                }
                onStreamVisible(raw.substringBefore("<widget_data").trimEnd())
            }
            return AiToolRunResult(reply, emptyList())
        }

        val fullSystem = baseSystemPrompt.trimEnd() + "\n\n" + toolsPromptSection(tools)
        val workingTurns = turns.toMutableList()
        val logs = mutableListOf<AiToolLog>()
        val toolsByName = tools.associateBy { it.name }

        for (round in 0 until maxRounds) {
            onToolActivity(null)
            val streamBuf = StringBuilder()
            val roundReply = Ai.stream(
                context = context,
                system = fullSystem,
                turns = workingTurns,
                maxTokens = maxTokens,
                effort = effort,
                onStatus = onStatus
            ) { piece ->
                val raw = synchronized(streamBuf) {
                    streamBuf.append(piece)
                    streamBuf.toString()
                }
                val visible = stripToolCalls(raw).substringBefore("<widget_data").trimEnd()
                onStreamVisible(visible)
            }

            val calls = extractToolCalls(roundReply)
            if (calls.isEmpty()) {
                onToolActivity(null)
                return AiToolRunResult(roundReply, logs)
            }

            val resultsBlock = buildString {
                for (call in calls.take(MAX_CALLS_PER_ROUND)) {
                    val label = toolsByName[call.name]?.displayLabel ?: call.name
                    onToolActivity("Running $label…")
                    val res = executor(call)
                    val ok = res.isSuccess
                    logs += AiToolLog(toolName = call.name, label = label, ok = ok)
                    val body = res.fold(
                        onSuccess = { it.take(MAX_TOOL_RESULT_CHARS) },
                        onFailure = { "Error: ${it.message ?: "Tool execution failed"}" }
                    )
                    append("<tool_result name=\"").append(call.name).append("\">\n")
                    append(body)
                    append("\n</tool_result>\n")
                }
            }.trimEnd()

            workingTurns += AiTurn(fromUser = false, text = roundReply)
            workingTurns += AiTurn(fromUser = true, text = resultsBlock)
        }

        // Final synthesis turn without further tool calls if maxRounds were exhausted.
        onToolActivity(null)
        workingTurns += AiTurn(
            fromUser = true,
            text = "Tool call limit reached. Give your final answer to the user now using the tool results already received."
        )
        val finalBuf = StringBuilder()
        val finalReply = Ai.stream(
            context = context,
            system = baseSystemPrompt,
            turns = workingTurns,
            maxTokens = maxTokens,
            effort = effort,
            onStatus = onStatus
        ) { piece ->
            val raw = synchronized(finalBuf) {
                finalBuf.append(piece)
                finalBuf.toString()
            }
            onStreamVisible(stripToolCalls(raw).substringBefore("<widget_data").trimEnd())
        }
        return AiToolRunResult(stripToolCalls(finalReply), logs)
    }

    /** Formats tool documentation and `<tool_call>` instructions for the system prompt. */
    internal fun toolsPromptSection(tools: List<AiToolDef>): String = buildString {
        appendLine("Today's date is ${java.time.LocalDate.now()}.")
        appendLine("Live tools connected for this conversation:")
        appendLine("You may call tools to read or write DayMark tasks, events, habits, and notes, or to fetch live external details.")
        appendLine("To invoke one or more tools, emit ONLY `<tool_call>` blocks and wait for `<tool_result>` before giving your final answer or `<widget_data>`:")
        appendLine("""<tool_call>{"name":"tool_name","arguments":{...}}</tool_call>""")
        appendLine()
        appendLine("Available tools:")
        for (tool in tools) {
            append("- ").append(tool.name).append(": ").append(tool.description)
            append(" | args: ").append(tool.parametersHint).append('\n')
        }
    }.trimEnd()

    /** Extracts `<tool_call>{"name":...,"arguments":{...}}</tool_call>` calls cleanly. Pure JVM-safe. */
    internal fun extractToolCalls(text: String): List<AiToolCall> {
        val out = mutableListOf<AiToolCall>()
        for (match in TOOL_CALL_PATTERN.findAll(text)) {
            val inner = match.groupValues[1]
            val jsonObj = TodayWidgetSkill.extractJsonObject(inner) ?: continue
            val name = extractJsonStringField(jsonObj, "name").trim()
            if (name.isEmpty()) continue
            val argsJson = extractJsonObjectField(jsonObj, "arguments") ?: "{}"
            out += AiToolCall(name = name, argumentsJson = argsJson)
        }
        return out
    }

    /** Strips completed `<tool_call>...</tool_call>` blocks and any trailing incomplete `<tool_call` tag. */
    internal fun stripToolCalls(text: String): String {
        val withoutComplete = TOOL_CALL_PATTERN.replace(text, "")
        val trailing = UNCLOSED_TOOL_CALL_START.find(withoutComplete)
        val trimmed = if (trailing != null) {
            withoutComplete.substring(0, trailing.range.first)
        } else {
            withoutComplete
        }
        return trimmed.trim()
    }

    internal fun hasJsonField(jsonObj: String, fieldName: String): Boolean =
        findTopLevelFieldValueStart(jsonObj, fieldName) != null

    internal fun extractJsonBoolField(jsonObj: String, fieldName: String, default: Boolean): Boolean {
        val valStart = findTopLevelFieldValueStart(jsonObj, fieldName) ?: return default
        return when {
            jsonObj.startsWith("true", valStart) -> true
            jsonObj.startsWith("false", valStart) -> false
            else -> default
        }
    }

    internal fun extractJsonStringField(jsonObj: String, fieldName: String): String {
        val valStart = findTopLevelFieldValueStart(jsonObj, fieldName) ?: return ""
        if (valStart >= jsonObj.length || jsonObj[valStart] != '"') return ""
        val out = StringBuilder()
        var i = valStart + 1
        while (i < jsonObj.length) {
            val ch = jsonObj[i++]
            if (ch == '"') return out.toString()
            if (ch == '\\' && i < jsonObj.length) {
                val esc = jsonObj[i++]
                when (esc) {
                    '"', '\\', '/' -> out.append(esc)
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'u' -> if (i + 4 <= jsonObj.length) {
                        val hex = jsonObj.substring(i, i + 4)
                        hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                        i += 4
                    }
                    else -> out.append(esc)
                }
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    internal fun extractJsonIntField(jsonObj: String, fieldName: String, default: Int): Int {
        val valStart = findTopLevelFieldValueStart(jsonObj, fieldName) ?: return default
        var i = valStart
        while (i < jsonObj.length && (jsonObj[i] == '-' || jsonObj[i] in '0'..'9')) i++
        return jsonObj.substring(valStart, i).toIntOrNull() ?: default
    }

    private fun extractJsonObjectField(jsonObj: String, fieldName: String): String? {
        val valStart = findTopLevelFieldValueStart(jsonObj, fieldName) ?: return null
        if (valStart >= jsonObj.length || jsonObj[valStart] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in valStart until jsonObj.length) {
            val ch = jsonObj[i]
            if (escaped) {
                escaped = false
            } else if (ch == '\\' && inString) {
                escaped = true
            } else if (ch == '"') {
                inString = !inString
            } else if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return TodayWidgetSkill.extractJsonObject(jsonObj.substring(valStart, i + 1))
                    }
                }
            }
        }
        return null
    }

    private fun findTopLevelFieldValueStart(jsonObj: String, fieldName: String): Int? {
        var i = 0
        while (i < jsonObj.length && jsonObj[i].isWhitespace()) i++
        if (i >= jsonObj.length || jsonObj[i] != '{') return null
        i++
        while (i < jsonObj.length) {
            while (i < jsonObj.length && jsonObj[i].isWhitespace()) i++
            if (i >= jsonObj.length || jsonObj[i] == '}') return null
            if (jsonObj[i] != '"') return null
            val keyEnd = findStringEnd(jsonObj, i)
            if (keyEnd < 0) return null
            val key = jsonObj.substring(i + 1, keyEnd)
            i = keyEnd + 1
            while (i < jsonObj.length && jsonObj[i].isWhitespace()) i++
            if (i >= jsonObj.length || jsonObj[i] != ':') return null
            i++
            while (i < jsonObj.length && jsonObj[i].isWhitespace()) i++
            if (key == fieldName) return i
            i = skipJsonValue(jsonObj, i)
            while (i < jsonObj.length && jsonObj[i].isWhitespace()) i++
            if (i < jsonObj.length && jsonObj[i] == ',') {
                i++
            } else {
                return null
            }
        }
        return null
    }

    private fun findStringEnd(s: String, openQuote: Int): Int {
        var i = openQuote + 1
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\') {
                i += 2
            } else if (ch == '"') {
                return i
            } else {
                i++
            }
        }
        return -1
    }

    private fun skipJsonValue(s: String, start: Int): Int {
        if (start >= s.length) return start
        return when (s[start]) {
            '"' -> (findStringEnd(s, start).takeIf { it >= 0 } ?: s.lastIndex) + 1
            '{', '[' -> {
                var depth = 0
                var inString = false
                var escaped = false
                var i = start
                while (i < s.length) {
                    val ch = s[i++]
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\' && inString) {
                        escaped = true
                    } else if (ch == '"') {
                        inString = !inString
                    } else if (!inString) {
                        if (ch == '{' || ch == '[') depth++
                        else if (ch == '}' || ch == ']') {
                            depth--
                            if (depth == 0) return i
                        }
                    }
                }
                s.length
            }
            else -> {
                var i = start
                while (i < s.length && s[i] != ',' && s[i] != '}' && s[i] != ']') i++
                i
            }
        }
    }
}
