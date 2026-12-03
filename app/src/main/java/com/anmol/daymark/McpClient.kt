package com.anmol.daymark

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Authentication scheme used for a remote MCP server connection. */
internal enum class McpAuthType(val label: String) {
    NONE("None"),
    BEARER("Bearer"),
    CUSTOM_HEADER("Header")
}

/** One discovered tool advertised by a connected MCP server. */
internal data class McpToolInfo(
    val name: String,
    val description: String = "",
    val inputSchemaJson: String = "{}"
)

/** Saved remote MCP server configuration and cached tool catalog. */
internal data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val authType: McpAuthType = McpAuthType.NONE,
    val headerName: String = "X-API-Key",
    val enabled: Boolean = true,
    val cachedTools: List<McpToolInfo> = emptyList(),
    val lastSyncedAt: Long = 0L,
    val lastError: String? = null
)

/** Optional MCP tool call executed automatically when a Today widget refreshes its data. */
internal data class McpRefreshCall(
    val serverId: String,
    val toolName: String,
    val argumentsJson: String = "{}"
)

/**
 * Local file store for remote MCP servers (`filesDir/mcp/servers.json`) plus Keystore-encrypted
 * auth tokens/headers stored separately via [KeyVault].
 */
internal object McpStore {
    private const val DIR_NAME = "mcp"
    private const val FILE_NAME = "servers.json"
    private const val SECRET_PREFS = "daymark_mcp_secrets"

    private val lock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Bumped on every store mutation so Compose screens re-read server configs and tools. */
    var version by mutableStateOf(0)
        private set

    private fun storageFile(context: Context): File =
        File(File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }, FILE_NAME)

    private fun secretPrefs(context: Context) =
        context.getSharedPreferences(SECRET_PREFS, Context.MODE_PRIVATE)

    private fun bumpVersion() {
        runCatching {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                version++
            } else {
                mainHandler.post { version++ }
            }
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

    fun list(context: Context): List<McpServerConfig> = synchronized(lock) {
        val file = storageFile(context)
        if (!file.isFile) return emptyList()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(::decodeServer)?.let(::add)
                }
            }.sortedBy { it.name.lowercase(Locale.ROOT) }
        }.getOrDefault(emptyList())
    }

    fun get(context: Context, id: String): McpServerConfig? =
        list(context).firstOrNull { it.id == id }

    /**
     * Inserts or updates [config], optionally updating the encrypted credential when [secretUpdate]
     * is non-null (pass `""` to remove, non-empty to replace, or `null` to keep existing).
     */
    fun upsert(context: Context, config: McpServerConfig, secretUpdate: String? = null) {
        synchronized(lock) {
            val existing = list(context).filterNot { it.id == config.id }
            val updated = (existing + config).sortedBy { it.name.lowercase(Locale.ROOT) }
            val arr = JSONArray()
            updated.forEach { arr.put(encodeServer(it)) }
            writeAtomic(storageFile(context), arr.toString())

            if (secretUpdate != null) {
                val clean = secretUpdate.trim()
                val edit = secretPrefs(context).edit()
                if (clean.isEmpty()) {
                    edit.remove("secret_${config.id}")
                } else {
                    edit.putString("secret_${config.id}", KeyVault.seal(clean))
                }
                edit.apply()
            }
        }
        bumpVersion()
    }

    fun hasSecret(context: Context, id: String): Boolean =
        !secretPrefs(context).getString("secret_$id", null).isNullOrBlank()

    fun secret(context: Context, id: String): String? =
        secretPrefs(context).getString("secret_$id", null)?.let { KeyVault.open(it) }

    fun secretTail(context: Context, id: String): String =
        secret(context, id)?.takeLast(4).orEmpty()

    fun delete(context: Context, id: String) {
        synchronized(lock) {
            val updated = list(context).filterNot { it.id == id }
            val arr = JSONArray()
            updated.forEach { arr.put(encodeServer(it)) }
            writeAtomic(storageFile(context), arr.toString())
            secretPrefs(context).edit().remove("secret_$id").apply()
        }
        bumpVersion()
    }

    private fun encodeServer(s: McpServerConfig): JSONObject {
        val toolsArr = JSONArray()
        s.cachedTools.forEach { tool ->
            toolsArr.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("inputSchemaJson", tool.inputSchemaJson)
            )
        }
        return JSONObject()
            .put("id", s.id)
            .put("name", s.name)
            .put("url", s.url)
            .put("authType", s.authType.name)
            .put("headerName", s.headerName)
            .put("enabled", s.enabled)
            .put("cachedTools", toolsArr)
            .put("lastSyncedAt", s.lastSyncedAt)
            .put("lastError", s.lastError ?: JSONObject.NULL)
    }

    private fun decodeServer(obj: JSONObject): McpServerConfig? {
        val id = obj.optString("id", "").trim()
        val url = obj.optString("url", "").trim()
        if (id.isEmpty() || url.isEmpty()) return null
        val auth = McpAuthType.entries.firstOrNull { it.name == obj.optString("authType") }
            ?: McpAuthType.NONE
        val toolsArr = obj.optJSONArray("cachedTools") ?: JSONArray()
        val tools = buildList(toolsArr.length()) {
            for (i in 0 until toolsArr.length()) {
                val t = toolsArr.optJSONObject(i) ?: continue
                val name = t.optString("name", "").trim()
                if (name.isEmpty()) continue
                add(
                    McpToolInfo(
                        name = name,
                        description = t.optString("description", ""),
                        inputSchemaJson = t.optString("inputSchemaJson", "{}").ifBlank { "{}" }
                    )
                )
            }
        }
        val err = if (obj.isNull("lastError")) null else obj.optString("lastError", "").ifBlank { null }
        return McpServerConfig(
            id = id,
            name = obj.optString("name", "MCP Server").ifBlank { "MCP Server" },
            url = url,
            authType = auth,
            headerName = obj.optString("headerName", "X-API-Key").ifBlank { "X-API-Key" },
            enabled = obj.optBoolean("enabled", true),
            cachedTools = tools,
            lastSyncedAt = obj.optLong("lastSyncedAt", 0L),
            lastError = err
        )
    }
}

/**
 * Pure Kotlin MCP JSON-RPC 2.0 and SSE framing helpers (JVM unit-testable without Android stubs).
 */
internal object McpProtocol {

    /** Builds a JSON-RPC 2.0 request envelope for [method] and raw JSON [paramsJson]. */
    fun buildJsonRpcRequest(id: Int, method: String, paramsJson: String = "{}"): String {
        val cleanParams = paramsJson.trim().ifEmpty { "{}" }
        return """{"jsonrpc":"2.0","id":$id,"method":"${escapeJsonString(method)}","params":$cleanParams}"""
    }

    /** Builds a JSON-RPC 2.0 notification envelope (no `id` field) for [method]. */
    fun buildJsonRpcNotification(method: String): String =
        """{"jsonrpc":"2.0","method":"${escapeJsonString(method)}"}"""

    /**
     * Parses an SSE payload (`text/event-stream`) into individual events and extracts the JSON-RPC
     * response object (preferring the last event containing `"result"` or `"error"`).
     */
    fun extractJsonRpcFromSse(sseBody: String): String? {
        if (sseBody.isBlank()) return null
        val events = parseSseEvents(sseBody)
        var fallbackJson: String? = null
        var rpcMatch: String? = null
        for ((eventName, dataPayload) in events) {
            if (eventName.equals("endpoint", ignoreCase = true)) continue
            val candidate = TodayWidgetSkill.extractJsonObject(dataPayload) ?: continue
            fallbackJson = candidate
            if (candidate.contains("\"result\"") || candidate.contains("\"error\"")) {
                rpcMatch = candidate
            }
        }
        return rpcMatch ?: fallbackJson
    }

    /** Extracts the target message POST endpoint from a legacy HTTP+SSE `event: endpoint` frame. */
    fun extractSseEndpointEvent(sseBody: String): String? {
        if (sseBody.isBlank()) return null
        for ((eventName, dataPayload) in parseSseEvents(sseBody)) {
            if (eventName.equals("endpoint", ignoreCase = true)) {
                val clean = dataPayload.trim()
                if (clean.isNotEmpty()) return clean
            }
        }
        return null
    }

    /** Resolves relative or root-relative [endpoint] against [baseUrl]. */
    fun resolveEndpointUrl(baseUrl: String, endpoint: String): String =
        URI(baseUrl.trim()).resolve(endpoint.trim()).toString()

    /** Produces a safe lowercase `[a-z0-9_]` identifier slug for AI tool names. */
    fun sanitizeSlug(raw: String): String {
        val slug = raw.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
        return slug.ifEmpty { "tool" }
    }

    private fun parseSseEvents(raw: String): List<Pair<String, String>> {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("\n\n+"))
        val out = ArrayList<Pair<String, String>>(blocks.size)
        for (block in blocks) {
            if (block.isBlank()) continue
            var eventName = ""
            val dataLines = mutableListOf<String>()
            for (line in block.split('\n')) {
                if (line.startsWith(":")) continue
                when {
                    line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                    line.startsWith("data:") -> {
                        val after = line.removePrefix("data:")
                        dataLines += if (after.startsWith(" ")) after.substring(1) else after
                    }
                }
            }
            if (dataLines.isNotEmpty()) {
                out += eventName to dataLines.joinToString("\n")
            }
        }
        return out
    }

    internal fun escapeJsonString(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }
}

/**
 * Client for remote Model Context Protocol (MCP) servers over Streamable HTTP (`POST` returning
 * JSON or `text/event-stream` with `Mcp-Session-Id`) and legacy HTTP+SSE (`GET` endpoint discovery).
 */
internal object McpClient {
    private const val PROTOCOL_VERSION = "2025-03-26"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_TOOL_OUTPUT_CHARS = 8000

    private val nextRpcId = AtomicInteger(1)

    /** Tests connectivity, initializes the MCP session, and lists up to 3 pages of offered tools. */
    suspend fun testAndDiscover(
        context: Context,
        server: McpServerConfig,
        secretOverride: String? = null
    ): Result<List<McpToolInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val secret = secretOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: McpStore.secret(context, server.id)
            openAndRun(server, secret) { session ->
                val allTools = mutableListOf<McpToolInfo>()
                var cursor: String? = null
                for (page in 0 until 3) {
                    val params = if (cursor.isNullOrBlank()) {
                        "{}"
                    } else {
                        "{\"cursor\":${JSONObject.quote(cursor)}}"
                    }
                    val result = session.rpc("tools/list", params)
                    val arr = result.optJSONArray("tools") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("name", "").trim()
                        if (name.isEmpty()) continue
                        val schemaStr = obj.optJSONObject("inputSchema")?.toString() ?: "{}"
                        allTools += McpToolInfo(
                            name = name,
                            description = obj.optString("description", "").trim(),
                            inputSchemaJson = schemaStr
                        )
                    }
                    cursor = result.optString("nextCursor", "").takeIf { it.isNotBlank() }
                    if (cursor == null) break
                }
                allTools
            }
        }
    }

    /** Calls a single named MCP tool on [server] with JSON object [argumentsJson] and returns text. */
    suspend fun callTool(
        context: Context,
        server: McpServerConfig,
        toolName: String,
        argumentsJson: String = "{}"
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanTool = toolName.trim()
            require(cleanTool.isNotEmpty()) { "MCP tool name is empty" }
            val validArgs = TodayWidgetSkill.extractJsonObject(argumentsJson) ?: "{}"
            val secret = McpStore.secret(context, server.id)
            openAndRun(server, secret) { session ->
                val params = """{"name":${JSONObject.quote(cleanTool)},"arguments":$validArgs}"""
                val result = session.rpc("tools/call", params)
                formatToolCallResult(result)
            }
        }
    }

    private fun interface McpSessionRunner<T> {
        fun run(session: McpRpcSession): T
    }

    private interface McpRpcSession {
        fun rpc(method: String, paramsJson: String): JSONObject
    }

    private fun <T> openAndRun(
        server: McpServerConfig,
        secret: String?,
        block: McpSessionRunner<T>
    ): T {
        val cleanUrl = validateHttpUrl(server.url)
        val streamable = StreamableHttpSession(cleanUrl, server, secret)
        return try {
            streamable.initialize()
            block.run(streamable)
        } catch (fallbackNeeded: LegacySseFallbackException) {
            openLegacySseSession(cleanUrl, server, secret, block)
        }
    }

    private class LegacySseFallbackException : Exception()

    private class StreamableHttpSession(
        private val url: String,
        private val server: McpServerConfig,
        private val secret: String?
    ) : McpRpcSession {
        private var sessionId: String? = null

        fun initialize() {
            val params = """
                {
                  "protocolVersion":"$PROTOCOL_VERSION",
                  "capabilities":{},
                  "clientInfo":{"name":"Daymark","version":"1.25.0"}
                }
            """.trimIndent()
            val id = nextRpcId.getAndIncrement()
            val body = McpProtocol.buildJsonRpcRequest(id, "initialize", params)
            val (code, respSessionId, payload) = postJsonRpc(
                targetUrl = url,
                server = server,
                secret = secret,
                sessionId = sessionId,
                payload = body,
                expectedRpcId = id,
                allowFallbackOn404Or405 = true
            )
            if (code == 404 || code == 405) {
                throw LegacySseFallbackException()
            }
            if (!respSessionId.isNullOrBlank()) {
                sessionId = respSessionId
            }
            unwrapRpcResult(payload ?: throw IOException("Empty initialize response from MCP server"))
            // Fire initialized notification; ignore non-fatal errors if server already moved to ready state.
            runCatching {
                postJsonRpc(
                    targetUrl = url,
                    server = server,
                    secret = secret,
                    sessionId = sessionId,
                    payload = McpProtocol.buildJsonRpcNotification("notifications/initialized"),
                    expectedRpcId = null,
                    allowFallbackOn404Or405 = false
                )
            }
        }

        override fun rpc(method: String, paramsJson: String): JSONObject {
            val id = nextRpcId.getAndIncrement()
            val body = McpProtocol.buildJsonRpcRequest(id, method, paramsJson)
            val (_, respSessionId, payload) = postJsonRpc(
                targetUrl = url,
                server = server,
                secret = secret,
                sessionId = sessionId,
                payload = body,
                expectedRpcId = id,
                allowFallbackOn404Or405 = false
            )
            if (!respSessionId.isNullOrBlank()) {
                sessionId = respSessionId
            }
            return unwrapRpcResult(payload ?: throw IOException("Empty response for $method"))
        }
    }

    private fun <T> openLegacySseSession(
        sseUrl: String,
        server: McpServerConfig,
        secret: String?,
        block: McpSessionRunner<T>
    ): T {
        val conn = (URL(sseUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "text/event-stream")
            applyAuthHeader(this, server, secret)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw IOException(formatHttpError(code, errBody))
            }
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            val firstEndpoint = readUntilEndpoint(reader, sseUrl)
                ?: throw IOException("MCP server did not advertise an SSE message endpoint.")

            val legacySession = object : McpRpcSession {
                override fun rpc(method: String, paramsJson: String): JSONObject {
                    val id = nextRpcId.getAndIncrement()
                    val req = McpProtocol.buildJsonRpcRequest(id, method, paramsJson)
                    val (_, _, immediatePayload) = postJsonRpc(
                        targetUrl = firstEndpoint,
                        server = server,
                        secret = secret,
                        sessionId = null,
                        payload = req,
                        expectedRpcId = id,
                        allowFallbackOn404Or405 = false
                    )
                    val responseJson = if (immediatePayload != null &&
                        (immediatePayload.has("result") || immediatePayload.has("error"))
                    ) {
                        immediatePayload
                    } else {
                        readUntilRpcResponse(reader, id)
                    }
                    return unwrapRpcResult(responseJson)
                }
            }

            // Initialize handshake over legacy SSE
            val initParams = """
                {
                  "protocolVersion":"$PROTOCOL_VERSION",
                  "capabilities":{},
                  "clientInfo":{"name":"Daymark","version":"1.25.0"}
                }
            """.trimIndent()
            legacySession.rpc("initialize", initParams)
            runCatching {
                postJsonRpc(
                    targetUrl = firstEndpoint,
                    server = server,
                    secret = secret,
                    sessionId = null,
                    payload = McpProtocol.buildJsonRpcNotification("notifications/initialized"),
                    expectedRpcId = null,
                    allowFallbackOn404Or405 = false
                )
            }
            return block.run(legacySession)
        } finally {
            conn.disconnect()
        }
    }

    private fun readUntilEndpoint(reader: BufferedReader, baseUrl: String): String? {
        while (true) {
            val (eventName, data) = readNextSseFrame(reader) ?: return null
            if (eventName.equals("endpoint", ignoreCase = true) && data.isNotBlank()) {
                return McpProtocol.resolveEndpointUrl(baseUrl, data)
            }
            McpProtocol.extractSseEndpointEvent("event: $eventName\ndata: $data\n\n")?.let {
                return McpProtocol.resolveEndpointUrl(baseUrl, it)
            }
        }
    }

    private fun readUntilRpcResponse(reader: BufferedReader, expectedId: Int): JSONObject {
        while (true) {
            val (_, data) = readNextSseFrame(reader)
                ?: throw IOException("SSE stream closed before MCP response arrived.")
            val jsonStr = TodayWidgetSkill.extractJsonObject(data) ?: continue
            val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: continue
            if (!obj.has("result") && !obj.has("error")) continue
            if (obj.optInt("id", -1) == expectedId || obj.optString("id") == expectedId.toString()) {
                return obj
            }
        }
    }

    private fun readNextSseFrame(reader: BufferedReader): Pair<String, String>? {
        var eventName = ""
        val dataLines = mutableListOf<String>()
        while (true) {
            val line = reader.readLine()
            if (line == null) {
                return if (dataLines.isNotEmpty()) eventName to dataLines.joinToString("\n") else null
            }
            if (line.isEmpty()) {
                if (dataLines.isNotEmpty()) {
                    return eventName to dataLines.joinToString("\n")
                }
                eventName = ""
                continue
            }
            if (line.startsWith(":")) continue
            when {
                line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                line.startsWith("data:") -> {
                    val after = line.removePrefix("data:")
                    dataLines += if (after.startsWith(" ")) after.substring(1) else after
                }
            }
        }
    }

    private fun postJsonRpc(
        targetUrl: String,
        server: McpServerConfig,
        secret: String?,
        sessionId: String?,
        payload: String,
        expectedRpcId: Int?,
        allowFallbackOn404Or405: Boolean
    ): Triple<Int, String?, JSONObject?> {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Accept", "application/json, text/event-stream")
            setRequestProperty("MCP-Protocol-Version", PROTOCOL_VERSION)
            if (!sessionId.isNullOrBlank()) {
                setRequestProperty("Mcp-Session-Id", sessionId)
            }
            applyAuthHeader(this, server, secret)
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload)
                writer.flush()
            }
            val code = conn.responseCode
            val returnedSessionId = conn.getHeaderField("Mcp-Session-Id")?.trim()?.takeIf { it.isNotEmpty() }
            if (allowFallbackOn404Or405 && (code == 404 || code == 405)) {
                return Triple(code, returnedSessionId, null)
            }
            if (code !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw IOException(formatHttpError(code, errBody))
            }
            if (expectedRpcId == null || code == 202 || code == 204) {
                return Triple(code, returnedSessionId, null)
            }
            val contentType = conn.contentType.orEmpty().lowercase(Locale.ROOT)
            if (contentType.contains("text/event-stream")) {
                val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                val json = readUntilRpcResponse(reader, expectedRpcId)
                Triple(code, returnedSessionId, json)
            } else {
                val body = conn.inputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (body.isBlank()) return Triple(code, returnedSessionId, null)
                val parsed = if (body.contains("data:")) {
                    McpProtocol.extractJsonRpcFromSse(body) ?: TodayWidgetSkill.extractJsonObject(body)
                } else {
                    TodayWidgetSkill.extractJsonObject(body) ?: body
                }
                val json = runCatching { JSONObject(parsed ?: body) }.getOrElse {
                    throw IOException("Invalid JSON-RPC response from MCP server.")
                }
                Triple(code, returnedSessionId, json)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun unwrapRpcResult(response: JSONObject): JSONObject {
        if (response.has("error") && !response.isNull("error")) {
            val errObj = response.optJSONObject("error")
            val message = errObj?.optString("message", "")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: response.opt("error")?.toString()
                ?: "MCP server returned an error"
            throw IOException(message)
        }
        return response.optJSONObject("result") ?: JSONObject()
    }

    private fun formatToolCallResult(result: JSONObject): String {
        val isError = result.optBoolean("isError", false)
        val chunks = mutableListOf<String>()
        val contentArr = result.optJSONArray("content")
        if (contentArr != null) {
            for (i in 0 until contentArr.length()) {
                val item = contentArr.optJSONObject(i) ?: continue
                when (item.optString("type", "").lowercase(Locale.ROOT)) {
                    "text" -> item.optString("text", "").trim().takeIf { it.isNotEmpty() }?.let { chunks += it }
                    "resource" -> {
                        val res = item.optJSONObject("resource")
                        val txt = res?.optString("text", "")?.trim().orEmpty()
                        val uri = res?.optString("uri", "")?.trim().orEmpty()
                        if (txt.isNotEmpty()) chunks += txt else if (uri.isNotEmpty()) chunks += uri
                    }
                    else -> {
                        val txt = item.optString("text", "").trim()
                        if (txt.isNotEmpty()) chunks += txt else chunks += item.toString()
                    }
                }
            }
        }
        if (chunks.isEmpty() && result.has("structuredContent") && !result.isNull("structuredContent")) {
            chunks += result.opt("structuredContent")?.toString().orEmpty()
        }
        val combined = chunks.joinToString("\n\n").trim()
        val finalText = if (isError) {
            throw IOException(combined.ifBlank { "MCP tool reported an error." })
        } else {
            combined.ifBlank { result.toString() }
        }
        return if (finalText.length <= MAX_TOOL_OUTPUT_CHARS) {
            finalText
        } else {
            finalText.take(MAX_TOOL_OUTPUT_CHARS - 1).trimEnd() + "…"
        }
    }

    private fun applyAuthHeader(conn: HttpURLConnection, server: McpServerConfig, secret: String?) {
        val cleanSecret = secret?.trim().orEmpty()
        if (cleanSecret.isEmpty()) return
        when (server.authType) {
            McpAuthType.NONE -> Unit
            McpAuthType.BEARER -> conn.setRequestProperty("Authorization", "Bearer $cleanSecret")
            McpAuthType.CUSTOM_HEADER -> {
                val header = server.headerName.trim().ifBlank { "X-API-Key" }
                conn.setRequestProperty(header, cleanSecret)
            }
        }
    }

    private fun validateHttpUrl(raw: String): String {
        val trimmed = raw.trim()
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.ENGLISH)
        require(scheme == "http" || scheme == "https") { "MCP URL must start with http:// or https://" }
        require(!uri.host.isNullOrBlank()) { "MCP URL host is missing" }
        return trimmed
    }

    private fun formatHttpError(code: Int, body: String): String {
        val msg = runCatching {
            val obj = JSONObject(body)
            obj.optJSONObject("error")?.optString("message", "")?.ifBlank { null }
                ?: obj.optString("message", "").ifBlank { null }
                ?: obj.optString("error", "").ifBlank { null }
        }.getOrNull()
        val detail = msg ?: body.trim().take(160)
        return if (detail.isNotBlank()) "MCP HTTP $code: $detail" else "MCP HTTP $code"
    }
}
