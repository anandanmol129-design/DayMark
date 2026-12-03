package com.anmol.daymark

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.coroutines.coroutineContext

/** Connected Gmail account profile metadata. */
internal data class GmailProfile(
    val email: String,
    val messagesTotal: Int,
    val threadsTotal: Int
)

/** Compact summary row for a Gmail message returned by search/list. */
internal data class GmailMessageSummary(
    val id: String,
    val threadId: String,
    val from: String,
    val subject: String,
    val date: String,
    val snippet: String,
    val unread: Boolean
)

/** Full decoded content for a single Gmail message. */
internal data class GmailMessageDetail(
    val id: String,
    val from: String,
    val to: String,
    val subject: String,
    val date: String,
    val body: String
)

/**
 * Built-in read-only Gmail connector using browser OAuth 2.0 PKCE (`S256`) with an ephemeral
 * loopback redirect (`http://127.0.0.1:<port>/oauth2redirect`). Supports build-time default
 * Google Desktop OAuth credentials (from `local.properties` via `BuildConfig`) as well as an
 * optional in-app override. All tokens and secrets are encrypted with hardware-backed [KeyVault].
 */
internal object GmailConnector {
    private const val PREFS = "daymark_gmail"
    private const val KEY_CLIENT_ID = "client_id"
    private const val KEY_CLIENT_SECRET = "client_secret"
    private const val KEY_ACCESS_TOKEN = "access_token"
    private const val KEY_REFRESH_TOKEN = "refresh_token"
    private const val KEY_ACCOUNT_EMAIL = "account_email"
    private const val KEY_EXPIRES_AT = "expires_at"
    private const val KEY_LAST_ERROR = "last_error"

    private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val GMAIL_BASE = "https://gmail.googleapis.com/gmail/v1/users/me"
    private const val SCOPE_READONLY = "https://www.googleapis.com/auth/gmail.readonly"
    private const val REDIRECT_PATH = "/oauth2redirect"
    internal const val APP_RETURN_URI = "daymark://gmail-oauth-return"
    private const val SIGN_IN_TIMEOUT_MS = 180_000
    private const val HTTP_TIMEOUT_MS = 12_000

    private val tokenLock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var activeSocket: ServerSocket? = null

    /** Bumped on every config or connection state change so Compose UI updates immediately. */
    var version by mutableStateOf(0)
        private set

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun bumpVersion() {
        runCatching {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                version++
            } else {
                mainHandler.post { version++ }
            }
        }
    }

    /** Returns true when this build bundles a default Desktop OAuth Client ID from `local.properties`. */
    fun hasBundledClient(): Boolean = BuildConfig.GMAIL_OAUTH_CLIENT_ID.trim().isNotEmpty()

    /** Returns any custom OAuth Client ID saved inside the app (empty when using the bundled default). */
    fun customClientId(context: Context): String =
        prefs(context).getString(KEY_CLIENT_ID, "").orEmpty().trim()

    /** Returns true when the user has saved a custom OAuth Client ID overriding any bundled default. */
    fun usingCustomClient(context: Context): Boolean = customClientId(context).isNotEmpty()

    /** Returns the active Google OAuth Client ID (custom override if set, else build-time default). */
    fun clientId(context: Context): String =
        resolveClientCredentials(
            customId = customClientId(context),
            customSecret = null,
            bundledId = BuildConfig.GMAIL_OAUTH_CLIENT_ID,
            bundledSecret = BuildConfig.GMAIL_OAUTH_CLIENT_SECRET
        ).first

    /** Returns true when either a bundled or custom Google OAuth Client ID is ready to launch browser login. */
    fun hasConfiguredClient(context: Context): Boolean = clientId(context).isNotEmpty()

    fun hasClientSecret(context: Context): Boolean =
        !prefs(context).getString(KEY_CLIENT_SECRET, null).isNullOrBlank()

    fun clientSecretTail(context: Context): String =
        prefs(context).getString(KEY_CLIENT_SECRET, null)
            ?.let { KeyVault.open(it) }
            ?.takeLast(4)
            .orEmpty()

    private fun effectiveClientCredentials(context: Context): Pair<String, String?> {
        val customSecret = prefs(context).getString(KEY_CLIENT_SECRET, null)?.let { KeyVault.open(it) }
        return resolveClientCredentials(
            customId = customClientId(context),
            customSecret = customSecret,
            bundledId = BuildConfig.GMAIL_OAUTH_CLIENT_ID,
            bundledSecret = BuildConfig.GMAIL_OAUTH_CLIENT_SECRET
        )
    }

    /** Saves or clears the optional in-app Google OAuth Client ID and Client Secret override. */
    fun saveClientConfig(context: Context, clientId: String, clientSecretUpdate: String? = null) {
        val cleanId = clientId.trim()
        val edit = prefs(context).edit()
        if (cleanId.isEmpty()) {
            edit.remove(KEY_CLIENT_ID)
        } else {
            edit.putString(KEY_CLIENT_ID, cleanId)
        }
        if (clientSecretUpdate != null) {
            val cleanSecret = clientSecretUpdate.trim()
            if (cleanSecret.isEmpty()) {
                edit.remove(KEY_CLIENT_SECRET)
            } else {
                edit.putString(KEY_CLIENT_SECRET, KeyVault.seal(cleanSecret))
            }
        }
        edit.apply()
        bumpVersion()
    }

    /** Clears any saved custom OAuth Client ID/Secret so the app falls back to bundled build defaults. */
    fun clearCustomClientConfig(context: Context) {
        prefs(context).edit()
            .remove(KEY_CLIENT_ID)
            .remove(KEY_CLIENT_SECRET)
            .apply()
        bumpVersion()
    }

    fun accountEmail(context: Context): String =
        prefs(context).getString(KEY_ACCOUNT_EMAIL, "").orEmpty().trim()

    fun lastError(context: Context): String? =
        prefs(context).getString(KEY_LAST_ERROR, null)?.takeIf { it.isNotBlank() }

    /** Returns true when Gmail is connected with a refresh token or active access token. */
    fun isConnected(context: Context): Boolean {
        val p = prefs(context)
        val hasRefresh = !p.getString(KEY_REFRESH_TOKEN, null).isNullOrBlank()
        if (hasRefresh) return true
        val access = p.getString(KEY_ACCESS_TOKEN, null)?.let { KeyVault.open(it) }.orEmpty()
        val expiresAt = p.getLong(KEY_EXPIRES_AT, 0L)
        return access.isNotBlank() && System.currentTimeMillis() < expiresAt - 10_000L
    }

    /** Clears tokens and account metadata while keeping any saved custom client override. */
    fun disconnect(context: Context) {
        cancelActiveSignIn()
        prefs(context).edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_ACCOUNT_EMAIL)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_LAST_ERROR)
            .apply()
        bumpVersion()
    }

    /** Cancels any in-flight loopback OAuth listener immediately. */
    fun cancelActiveSignIn() {
        val sock = activeSocket
        activeSocket = null
        runCatching { sock?.close() }
    }

    /**
     * Launches Google's browser OAuth 2.0 PKCE (`S256`) consent flow with an ephemeral loopback
     * redirect (`http://127.0.0.1:<port>/oauth2redirect`) and returns the verified [GmailProfile].
     */
    suspend fun startOAuthSignIn(context: Context): Result<GmailProfile> {
        val (clientId, clientSecret) = effectiveClientCredentials(context)
        if (clientId.isBlank()) {
            return Result.failure(
                IllegalStateException(
                    "Google OAuth Client ID isn't configured yet. Add a Desktop OAuth Client ID under OAuth client settings below."
                )
            )
        }

        return withContext(Dispatchers.IO) {
            cancelActiveSignIn()
            var serverSocket: ServerSocket? = null
            var registration: kotlinx.coroutines.DisposableHandle? = null
            try {
                val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
                    soTimeout = SIGN_IN_TIMEOUT_MS
                }
                serverSocket = socket
                activeSocket = socket
                val job = coroutineContext[Job]
                registration = job?.invokeOnCompletion {
                    if (activeSocket === socket) activeSocket = null
                    runCatching { socket.close() }
                }

                val verifier = generateRandomUrlSafe(48)
                val challenge = generateCodeChallenge(verifier)
                val state = generateRandomUrlSafe(24)
                val redirectUri = "http://127.0.0.1:${socket.localPort}$REDIRECT_PATH"
                val authUrl = buildAuthUrl(clientId, redirectUri, challenge, state)

                withContext(Dispatchers.Main) {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }

                val params = awaitLoopbackCallback(socket)
                val returnedError = params["error"]
                if (!returnedError.isNullOrBlank()) {
                    throw IOException("Google sign-in denied: $returnedError")
                }
                val returnedState = params["state"].orEmpty()
                if (returnedState != state) {
                    throw IOException("OAuth state mismatch. Please try signing in again.")
                }
                val code = params["code"]?.takeIf { it.isNotBlank() }
                    ?: throw IOException("Authorization code missing from Google callback.")

                exchangeAuthorizationCode(
                    context = context,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    code = code,
                    redirectUri = redirectUri,
                    codeVerifier = verifier
                )

                val profile = testConnection(context).getOrThrow()
                prefs(context).edit()
                    .remove(KEY_LAST_ERROR)
                    .apply()
                bumpVersion()
                Result.success(profile)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = t.message ?: "Google sign-in failed."
                prefs(context).edit().putString(KEY_LAST_ERROR, msg).apply()
                bumpVersion()
                Result.failure(IOException(msg, t))
            } finally {
                registration?.dispose()
                if (activeSocket === serverSocket) activeSocket = null
                runCatching { serverSocket?.close() }
            }
        }
    }

    private fun awaitLoopbackCallback(socket: ServerSocket): Map<String, String> {
        val deadline = System.currentTimeMillis() + SIGN_IN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val client = try {
                socket.accept()
            } catch (_: SocketTimeoutException) {
                throw IOException("Sign-in timed out before Google redirected back.")
            }
            val parsed = handleSingleLoopbackClient(client)
            if (parsed != null) return parsed
        }
        throw IOException("Sign-in timed out before Google redirected back.")
    }

    private fun handleSingleLoopbackClient(client: Socket): Map<String, String>? {
        return client.use { sock ->
            sock.soTimeout = 5_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine().orEmpty()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val target = requestLine.split(' ').getOrNull(1).orEmpty()
            if (!target.startsWith(REDIRECT_PATH)) {
                writeHttpResponse(sock, "404 Not Found", "<html><body>Not found</body></html>")
                return@use null
            }
            val params = parseQueryParams(requestLine)
            val err = params["error"]
            val body = buildLoopbackResultHtml(success = err.isNullOrBlank())
            writeHttpResponse(sock, "200 OK", body)
            params
        }
    }

    private fun buildLoopbackResultHtml(success: Boolean): String {
        val heading = if (success) "Gmail connected to Daymark" else "Sign-in did not complete"
        val subtitle = if (success) {
            "Returning to Daymark… You can close this tab."
        } else {
            "Return to Daymark to review details."
        }
        return """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
            body{font-family:sans-serif;padding:36px 24px;text-align:center;color:#221A16;background:#FBF9F6}
            a.btn{display:inline-block;margin-top:16px;padding:12px 22px;border-radius:12px;background:#3D5AFE;color:#fff;text-decoration:none;font-weight:600}
            @media(prefers-color-scheme:dark){body{color:#EDEAE3;background:#1A1917}a.btn{background:#9DB8FF;color:#161B2E}}
            </style>
            </head><body>
            <h2>$heading</h2>
            <p>$subtitle</p>
            <a class="btn" href="$APP_RETURN_URI">Return to Daymark</a>
            <script>setTimeout(function(){window.location.href="$APP_RETURN_URI";},180);</script>
            </body></html>
        """.trimIndent()
    }

    private fun writeHttpResponse(sock: Socket, status: String, htmlBody: String) {
        val bytes = htmlBody.toByteArray(Charsets.UTF_8)
        val out = sock.getOutputStream()
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun exchangeAuthorizationCode(
        context: Context,
        clientId: String,
        clientSecret: String?,
        code: String,
        redirectUri: String,
        codeVerifier: String
    ) {
        val fields = mutableListOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "code_verifier" to codeVerifier
        )
        if (!clientSecret.isNullOrBlank()) {
            fields += "client_secret" to clientSecret
        }
        val json = postForm(TOKEN_ENDPOINT, fields)
        saveTokensFromJson(context, json)
    }

    private fun saveTokensFromJson(context: Context, json: JSONObject) {
        val access = json.optString("access_token", "").trim()
        if (access.isBlank()) {
            throw IOException("OAuth response did not include an access token.")
        }
        val refresh = json.optString("refresh_token", "").trim()
        val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
        val expiresAt = System.currentTimeMillis() + expiresIn * 1000L

        val edit = prefs(context).edit()
            .putString(KEY_ACCESS_TOKEN, KeyVault.seal(access))
            .putLong(KEY_EXPIRES_AT, expiresAt)
        if (refresh.isNotEmpty()) {
            edit.putString(KEY_REFRESH_TOKEN, KeyVault.seal(refresh))
        }
        edit.apply()
        bumpVersion()
    }

    /** Returns a valid Gmail access token, silently refreshing via the stored OAuth refresh token when needed. */
    private fun getValidAccessToken(context: Context, forceRefresh: Boolean = false): String = synchronized(tokenLock) {
        val p = prefs(context)
        val existingAccess = p.getString(KEY_ACCESS_TOKEN, null)?.let { KeyVault.open(it) }.orEmpty()
        val expiresAt = p.getLong(KEY_EXPIRES_AT, 0L)
        if (!forceRefresh && existingAccess.isNotBlank() && System.currentTimeMillis() < expiresAt - 60_000L) {
            return existingAccess
        }
        val refreshToken = p.getString(KEY_REFRESH_TOKEN, null)?.let { KeyVault.open(it) }.orEmpty()
        val (clientId, clientSecret) = effectiveClientCredentials(context)
        if (refreshToken.isBlank() || clientId.isBlank()) {
            throw IOException("Gmail session expired. Tap Continue with Google in Connections.")
        }
        val fields = mutableListOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to clientId
        )
        if (!clientSecret.isNullOrBlank()) {
            fields += "client_secret" to clientSecret
        }
        val json = try {
            postForm(TOKEN_ENDPOINT, fields)
        } catch (e: IOException) {
            prefs(context).edit().putString(KEY_LAST_ERROR, e.message ?: "Token refresh failed").apply()
            bumpVersion()
            throw e
        }
        saveTokensFromJson(context, json)
        return prefs(context).getString(KEY_ACCESS_TOKEN, null)?.let { KeyVault.open(it) }.orEmpty()
    }

    /** Verifies Gmail connectivity via `/users/me/profile` and caches the signed-in email address. */
    suspend fun testConnection(context: Context): Result<GmailProfile> = withContext(Dispatchers.IO) {
        runCatching {
            val json = gmailGetJson(context, "$GMAIL_BASE/profile")
            val email = json.optString("emailAddress", "").trim()
            val messagesTotal = json.optInt("messagesTotal", 0)
            val threadsTotal = json.optInt("threadsTotal", 0)
            if (email.isNotEmpty()) {
                prefs(context).edit()
                    .putString(KEY_ACCOUNT_EMAIL, email)
                    .remove(KEY_LAST_ERROR)
                    .apply()
                bumpVersion()
            }
            GmailProfile(email = email, messagesTotal = messagesTotal, threadsTotal = threadsTotal)
        }.onFailure { err ->
            prefs(context).edit().putString(KEY_LAST_ERROR, err.message ?: "Profile lookup failed").apply()
            bumpVersion()
        }
    }

    /** Searches Gmail messages matching [query] and fetches compact headers in parallel. */
    suspend fun searchMessages(
        context: Context,
        query: String = "newer_than:1d",
        maxResults: Int = 12
    ): Result<List<GmailMessageSummary>> = withContext(Dispatchers.IO) {
        runCatching {
            val capped = maxResults.coerceIn(1, 20)
            val encodedQ = URLEncoder.encode(query.trim().ifEmpty { "newer_than:1d" }, "UTF-8")
            val listUrl = "$GMAIL_BASE/messages?maxResults=$capped&q=$encodedQ"
            val listJson = gmailGetJson(context, listUrl)
            val msgs = listJson.optJSONArray("messages") ?: return@runCatching emptyList()
            val ids = buildList(msgs.length()) {
                for (i in 0 until msgs.length()) {
                    val id = msgs.optJSONObject(i)?.optString("id", "").orEmpty()
                    if (id.isNotBlank()) add(id)
                }
            }
            if (ids.isEmpty()) return@runCatching emptyList()

            coroutineScope {
                ids.map { id ->
                    async {
                        val encId = URLEncoder.encode(id, "UTF-8")
                        val metaUrl = "$GMAIL_BASE/messages/$encId?format=metadata" +
                            "&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date"
                        val msgJson = gmailGetJson(context, metaUrl)
                        parseMessageSummary(msgJson)
                    }
                }.awaitAll()
            }
        }
    }

    /** Reads a single Gmail message's headers and decoded plain-text body. */
    suspend fun readMessage(
        context: Context,
        messageId: String,
        maxChars: Int = 4000
    ): Result<GmailMessageDetail> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanId = messageId.trim()
            require(cleanId.isNotEmpty()) { "messageId is required" }
            val encId = URLEncoder.encode(cleanId, "UTF-8")
            val msgJson = gmailGetJson(context, "$GMAIL_BASE/messages/$encId?format=full")
            val payload = msgJson.optJSONObject("payload") ?: JSONObject()
            val headers = headerMap(payload.optJSONArray("headers"))
            val bodyRaw = extractBodyFromPayload(payload)
                .ifBlank { decodeHtmlBasic(msgJson.optString("snippet", "")) }
            GmailMessageDetail(
                id = msgJson.optString("id", cleanId),
                from = headers["from"].orEmpty(),
                to = headers["to"].orEmpty(),
                subject = headers["subject"].orEmpty().ifBlank { "(No subject)" },
                date = headers["date"].orEmpty(),
                body = truncateText(bodyRaw.trim(), maxChars)
            )
        }
    }

    /** Lists the user's Gmail labels. */
    suspend fun listLabels(context: Context): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val json = gmailGetJson(context, "$GMAIL_BASE/labels")
            val arr = json.optJSONArray("labels") ?: return@runCatching emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    if (name.isNotEmpty()) add(name)
                }
            }.sorted()
        }
    }

    /** Fetches recent Gmail messages for widget refresh prompts, emitting clear honest states if disconnected or empty. */
    suspend fun fetchForWidget(
        context: Context,
        query: String = "newer_than:1d",
        maxResults: Int = 15,
        maxChars: Int = 8000
    ): String {
        if (!isConnected(context)) {
            return "(Gmail is not connected yet. Open Settings › Today widgets › Connections to connect Google.)"
        }
        val cleanQuery = query.trim().ifBlank { "newer_than:1d" }
        return searchMessages(context, query = cleanQuery, maxResults = maxResults).fold(
            onSuccess = { items ->
                if (items.isEmpty()) {
                    "(No Gmail messages matched \"$cleanQuery\".)"
                } else {
                    formatSummariesForAi(items, maxChars)
                }
            },
            onFailure = { err ->
                "(Gmail fetch failed: ${err.message ?: "error"})"
            }
        )
    }

    private fun formatSummariesForAi(items: List<GmailMessageSummary>, maxChars: Int): String {
        val out = StringBuilder()
        for (item in items) {
            val unreadTag = if (item.unread) "[UNREAD] " else ""
            val line = buildString {
                append(unreadTag)
                append("[id:").append(item.id).append("] ")
                if (item.from.isNotBlank()) append(item.from).append(" — ")
                append(item.subject.ifBlank { "(No subject)" })
                if (item.date.isNotBlank()) append(" (").append(item.date).append(')')
                if (item.snippet.isNotBlank()) append("\n  ").append(item.snippet)
            }
            if (out.isEmpty()) {
                if (line.length <= maxChars) {
                    out.append(line)
                } else {
                    out.append(truncateText(line, maxChars))
                    break
                }
            } else if (out.length + 2 + line.length <= maxChars) {
                out.append("\n\n").append(line)
            } else {
                break
            }
        }
        return out.toString()
    }

    private fun parseMessageSummary(json: JSONObject): GmailMessageSummary {
        val payload = json.optJSONObject("payload")
        val headers = headerMap(payload?.optJSONArray("headers"))
        val labels = json.optJSONArray("labelIds")
        var unread = false
        if (labels != null) {
            for (i in 0 until labels.length()) {
                if (labels.optString(i) == "UNREAD") {
                    unread = true
                    break
                }
            }
        }
        return GmailMessageSummary(
            id = json.optString("id", ""),
            threadId = json.optString("threadId", ""),
            from = headers["from"].orEmpty(),
            subject = headers["subject"].orEmpty().ifBlank { "(No subject)" },
            date = headers["date"].orEmpty(),
            snippet = decodeHtmlBasic(json.optString("snippet", "").trim()),
            unread = unread
        )
    }

    private fun headerMap(arr: JSONArray?): Map<String, String> {
        if (arr == null) return emptyMap()
        val map = LinkedHashMap<String, String>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name", "").trim().lowercase()
            if (name.isNotEmpty() && name !in map) {
                map[name] = obj.optString("value", "").trim()
            }
        }
        return map
    }

    private fun extractBodyFromPayload(payload: JSONObject): String {
        val plain = findMimeBody(payload, "text/plain")
        if (plain.isNotBlank()) return plain
        val html = findMimeBody(payload, "text/html")
        if (html.isNotBlank()) return WidgetFeedFetcher.stripHtml(html)
        val rawData = payload.optJSONObject("body")?.optString("data", "").orEmpty()
        return if (rawData.isNotBlank()) decodeBase64Url(rawData) else ""
    }

    private fun findMimeBody(part: JSONObject, targetMime: String): String {
        val mime = part.optString("mimeType", "").lowercase()
        val data = part.optJSONObject("body")?.optString("data", "").orEmpty()
        if (mime.startsWith(targetMime) && data.isNotBlank()) {
            return decodeBase64Url(data)
        }
        val parts = part.optJSONArray("parts") ?: return ""
        for (i in 0 until parts.length()) {
            val child = parts.optJSONObject(i) ?: continue
            val found = findMimeBody(child, targetMime)
            if (found.isNotBlank()) return found
        }
        return ""
    }

    private fun gmailGetJson(
        context: Context,
        url: String,
        allowRetry: Boolean = true,
        forceRefresh: Boolean = false
    ): JSONObject {
        val token = getValidAccessToken(context, forceRefresh = forceRefresh)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = HTTP_TIMEOUT_MS
            readTimeout = HTTP_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
        }
        val retryAfter401 = try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val hasRefresh = !prefs(context).getString(KEY_REFRESH_TOKEN, null).isNullOrBlank()
            if (code == 401 && allowRetry && hasRefresh) {
                true
            } else if (code !in 200..299) {
                throw IOException(extractGoogleApiError(code, body))
            } else {
                return JSONObject(body)
            }
        } finally {
            conn.disconnect()
        }
        if (retryAfter401) {
            return gmailGetJson(context, url, allowRetry = false, forceRefresh = true)
        }
        throw IOException("Gmail authorization failed.")
    }

    private fun postForm(url: String, fields: List<Pair<String, String>>): JSONObject {
        val encodedBody = fields.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = HTTP_TIMEOUT_MS
            readTimeout = HTTP_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(encodedBody)
                writer.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException(extractOAuthError(code, body))
            }
            JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun extractOAuthError(code: Int, body: String): String {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val desc = json?.optString("error_description", "")?.trim().orEmpty()
        val err = json?.optString("error", "")?.trim().orEmpty()
        val detail = desc.ifBlank { err }.ifBlank { body.take(180).trim() }
        val base = if (detail.isNotBlank()) "Google OAuth HTTP $code: $detail" else "Google OAuth HTTP $code"
        return if (detail.contains("client_secret", ignoreCase = true)) {
            "$base (Desktop OAuth clients require the Client Secret too.)"
        } else {
            base
        }
    }

    private fun extractGoogleApiError(code: Int, body: String): String {
        val msg = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message", "")?.trim().orEmpty()
        }.getOrDefault("")
        val detail = msg.ifBlank { body.take(180).trim() }
        return if (detail.isNotBlank()) "Gmail API HTTP $code: $detail" else "Gmail API HTTP $code"
    }

    private fun generateRandomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun decodeHtmlBasic(raw: String): String = raw
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")

    private fun truncateText(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        return if (maxChars == 1) text.take(1) else text.take(maxChars - 1).trimEnd() + "…"
    }

    /** Generates RFC 7636 PKCE `S256` code challenge for [verifier]. Pure JVM-safe. */
    internal fun generateCodeChallenge(verifier: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
    }

    /** Decodes base64url (or standard base64) payload bytes into UTF-8 text. Pure JVM-safe. */
    internal fun decodeBase64Url(encoded: String): String {
        val normalized = encoded.trim()
            .replace("\r", "")
            .replace("\n", "")
            .replace('+', '-')
            .replace('/', '_')
            .trimEnd('=')
        if (normalized.isEmpty()) return ""
        return runCatching {
            String(Base64.getUrlDecoder().decode(normalized), Charsets.UTF_8)
        }.getOrDefault("")
    }

    /** Parses query parameters from an HTTP request line (`GET /path?k=v HTTP/1.1`) or URL. Pure JVM-safe. */
    internal fun parseQueryParams(requestLine: String): Map<String, String> {
        val trimmed = requestLine.trim()
        val target = if (' ' in trimmed && (trimmed.startsWith("GET ") || trimmed.startsWith("POST "))) {
            trimmed.split(Regex("\\s+")).getOrNull(1).orEmpty()
        } else {
            trimmed
        }
        val queryIdx = target.indexOf('?')
        if (queryIdx < 0 || queryIdx == target.lastIndex) return emptyMap()
        val query = target.substring(queryIdx + 1).substringBefore('#')
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = URLDecoder.decode(rawKey, "UTF-8")
            val value = URLDecoder.decode(rawVal, "UTF-8")
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }

    /** Builds the Google OAuth 2.0 authorization URL with PKCE S256 & offline refresh scope. Pure JVM-safe. */
    internal fun buildAuthUrl(
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String
    ): String {
        val params = listOf(
            "client_id" to clientId.trim(),
            "redirect_uri" to redirectUri,
            "response_type" to "code",
            "scope" to SCOPE_READONLY,
            "access_type" to "offline",
            "prompt" to "consent",
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
            "state" to state
        ).joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$AUTH_ENDPOINT?$params"
    }

    /**
     * Resolves the effective OAuth Client ID and optional Client Secret without mixing a custom
     * Client ID with a bundled Client Secret. Pure JVM-safe.
     */
    internal fun resolveClientCredentials(
        customId: String,
        customSecret: String?,
        bundledId: String,
        bundledSecret: String
    ): Pair<String, String?> {
        val cleanCustomId = customId.trim()
        if (cleanCustomId.isNotEmpty()) {
            return cleanCustomId to customSecret?.trim()?.takeIf { it.isNotEmpty() }
        }
        val cleanBundledId = bundledId.trim()
        if (cleanBundledId.isNotEmpty()) {
            return cleanBundledId to bundledSecret.trim().takeIf { it.isNotEmpty() }
        }
        return "" to null
    }
}
