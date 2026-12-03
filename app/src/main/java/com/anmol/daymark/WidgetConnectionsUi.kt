package com.anmol.daymark

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Clean "Continue with Google" sheet for read-only Gmail access (`gmail.readonly`).
 * Opens the system browser to Google's OAuth 2.0 PKCE consent flow using either build-time
 * default credentials (from `local.properties`) or an optional in-app custom OAuth client override.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GmailConnectionSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gmailVer = GmailConnector.version

    val connected = remember(gmailVer) { GmailConnector.isConnected(context) }
    val accountEmail = remember(gmailVer) { GmailConnector.accountEmail(context) }
    val lastStoredErr = remember(gmailVer) { GmailConnector.lastError(context) }
    val hasBundled = remember { GmailConnector.hasBundledClient() }
    val usingCustom = remember(gmailVer) { GmailConnector.usingCustomClient(context) }
    val hasConfiguredClient = remember(gmailVer) { GmailConnector.hasConfiguredClient(context) }
    val hasSecret = remember(gmailVer) { GmailConnector.hasClientSecret(context) }
    val secretTail = remember(gmailVer) { GmailConnector.clientSecretTail(context) }

    var clientIdInput by remember { mutableStateOf(GmailConnector.customClientId(context)) }
    var clientSecretInput by remember { mutableStateOf("") }
    var clearSecretOnSave by remember { mutableStateOf(false) }

    var signInJob by remember { mutableStateOf<Job?>(null) }
    var testing by remember { mutableStateOf(false) }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(lastStoredErr) }
    var showAdvanced by remember { mutableStateOf(!hasConfiguredClient) }

    val signingIn = signInJob?.isActive == true
    val busy = signingIn || testing

    fun persistCustomConfig(): Boolean {
        val cleanId = clientIdInput.trim()
        val secretUpdate = when {
            clearSecretOnSave -> ""
            clientSecretInput.isNotBlank() -> clientSecretInput.trim()
            else -> null
        }
        GmailConnector.saveClientConfig(context, cleanId, secretUpdate)
        clientSecretInput = ""
        clearSecretOnSave = false
        return GmailConnector.hasConfiguredClient(context)
    }

    fun startContinueWithGoogle() {
        if (busy) return
        val hasUnsavedCustomEdit = clientIdInput.trim() != GmailConnector.customClientId(context) ||
            clientSecretInput.isNotBlank() ||
            clearSecretOnSave
        if (hasUnsavedCustomEdit) {
            persistCustomConfig()
        }
        if (!GmailConnector.hasConfiguredClient(context)) {
            showAdvanced = true
            feedbackMsg = null
            errorMsg = "Enter a Google Desktop OAuth Client ID and Client Secret below first, then tap Continue with Google."
            return
        }
        errorMsg = null
        feedbackMsg = "Opening Google sign-in in your browser…"
        signInJob = scope.launch {
            try {
                GmailConnector.startOAuthSignIn(context).fold(
                    onSuccess = { profile ->
                        feedbackMsg = if (profile.email.isNotBlank()) {
                            "Connected · ${profile.email}"
                        } else {
                            "Connected to Gmail"
                        }
                        errorMsg = null
                    },
                    onFailure = { err ->
                        feedbackMsg = null
                        errorMsg = err.message ?: "Google sign-in failed."
                    }
                )
            } catch (ce: CancellationException) {
                feedbackMsg = null
                throw ce
            } finally {
                signInJob = null
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            if (signingIn) GmailConnector.cancelActiveSignIn()
            signInJob?.cancel()
            onDismiss()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        containerColor = GlassSheet.copy(alpha = 1f),
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 720.dp)
                .imePadding()
                .navigationBarsPadding()
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, top = 18.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(ZenIcon.Inbox, TodoBlue, 20.dp)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text("Gmail", color = TodoText, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (connected && accountEmail.isNotBlank()) "Connected · $accountEmail"
                        else if (connected) "Connected · Read-only access"
                        else "Read-only access for summaries & search",
                        color = if (connected) TodoBlue else TodoMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (signingIn) GmailConnector.cancelActiveSignIn()
                            signInJob?.cancel()
                            onDismiss()
                        }
                        .semantics { contentDescription = "Close" },
                    contentAlignment = Alignment.Center
                ) {
                    Glyph(ZenIcon.Close, TodoMuted, 20.dp)
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (connected) {
                    Surface(
                        color = TodoCard,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, TodoBlue.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Glyph(ZenIcon.CircleCheck, TodoBlue, 18.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                Text(
                                    accountEmail.ifBlank { "Google account connected" },
                                    color = TodoText,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    "Scope: gmail.readonly · Encrypted on device",
                                    color = TodoMuted,
                                    fontSize = 11.5.sp
                                )
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(TodoCardRaised)
                                .clickable(enabled = !busy) {
                                    testing = true
                                    errorMsg = null
                                    feedbackMsg = null
                                    scope.launch {
                                        GmailConnector.testConnection(context).fold(
                                            onSuccess = { prof ->
                                                feedbackMsg = "Verified · ${prof.email} (${prof.messagesTotal} messages)"
                                            },
                                            onFailure = { err ->
                                                errorMsg = err.message ?: "Test failed."
                                            }
                                        )
                                        testing = false
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Glyph(ZenIcon.Sync, TodoBlue, 15.dp)
                            Text(
                                if (testing) "Testing…" else "Test connection",
                                color = TodoText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(start = 6.dp)
                            )
                        }
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(TodoCardRaised)
                                .clickable(enabled = !busy) {
                                    GmailConnector.disconnect(context)
                                    feedbackMsg = "Disconnected Gmail."
                                    errorMsg = null
                                }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Disconnect",
                                color = Danger,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                } else {
                    Text(
                        "Opens your browser to sign in with Google and grant read-only Gmail access for widgets and search.",
                        color = TodoMuted,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = { startContinueWithGoogle() },
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TodoBlue,
                                contentColor = OnAccent,
                                disabledContainerColor = TodoCardRaised,
                                disabledContentColor = TodoMuted
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                if (signingIn) "Waiting for browser…" else "Continue with Google",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                modifier = Modifier.padding(vertical = 3.dp)
                            )
                        }
                        if (signingIn) {
                            Text(
                                "Cancel",
                                color = Danger,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(TodoCardRaised)
                                    .clickable {
                                        GmailConnector.cancelActiveSignIn()
                                        signInJob?.cancel()
                                        feedbackMsg = null
                                    }
                                    .padding(horizontal = 14.dp, vertical = 13.dp)
                            )
                        }
                    }
                }

                feedbackMsg?.let { msg ->
                    Text(msg, color = TodoBlue, fontSize = 12.5.sp, lineHeight = 17.sp)
                }
                errorMsg?.let { err ->
                    Text(err, color = Danger, fontSize = 12.5.sp, lineHeight = 17.sp)
                }

                Surface(
                    color = TodoCard,
                    shape = RoundedCornerShape(16.dp),
                    border = GlassStroke,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { showAdvanced = !showAdvanced }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "OAuth client settings",
                                    color = TodoMuted,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    when {
                                        usingCustom -> "Using custom OAuth client"
                                        hasBundled -> "Using built-in OAuth client"
                                        else -> "Not configured yet"
                                    },
                                    color = TodoMuted.copy(alpha = 0.75f),
                                    fontSize = 11.sp
                                )
                            }
                            Glyph(
                                if (showAdvanced) ZenIcon.ChevronUp else ZenIcon.ChevronDown,
                                TodoMuted,
                                15.dp
                            )
                        }
                        if (showAdvanced) {
                            Column(
                                Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    if (hasBundled && !usingCustom) {
                                        "This build includes a default Google OAuth client. Leave these blank to keep using it, or enter your own Desktop OAuth client below."
                                    } else {
                                        "Create a Desktop app OAuth 2.0 client in Google Cloud Console (with Gmail API enabled) and paste its Client ID and Client Secret below."
                                    },
                                    color = TodoMuted,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp
                                )

                                StudioFieldLabel("Desktop OAuth Client ID")
                                StudioTextField(
                                    value = clientIdInput,
                                    onValueChange = { clientIdInput = it },
                                    placeholder = if (hasBundled) "Leave blank to use built-in client" else "xxxx.apps.googleusercontent.com",
                                    singleLine = true,
                                    keyboardType = KeyboardType.Uri
                                )
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    StudioFieldLabel("Client secret")
                                    Spacer(Modifier.weight(1f))
                                    if (hasSecret && !clearSecretOnSave) {
                                        Text(
                                            "Clear",
                                            color = Danger,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .clickable {
                                                    clearSecretOnSave = true
                                                    clientSecretInput = ""
                                                }
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                StudioTextField(
                                    value = clientSecretInput,
                                    onValueChange = {
                                        clientSecretInput = it
                                        if (it.isNotEmpty()) clearSecretOnSave = false
                                    },
                                    placeholder = when {
                                        clearSecretOnSave -> "Saved secret will be cleared"
                                        hasSecret && secretTail.isNotEmpty() -> "Saved (••••$secretTail) — leave blank to keep"
                                        hasSecret -> "Saved — leave blank to keep"
                                        hasBundled && !usingCustom -> "Leave blank to use built-in secret"
                                        else -> "GOCSPX-…"
                                    },
                                    singleLine = true,
                                    keyboardType = KeyboardType.Password,
                                    password = true
                                )
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (hasBundled && usingCustom) {
                                        Text(
                                            "Reset to default",
                                            color = TodoMuted,
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(TodoCardRaised)
                                                .clickable(enabled = !busy) {
                                                    GmailConnector.clearCustomClientConfig(context)
                                                    clientIdInput = ""
                                                    clientSecretInput = ""
                                                    clearSecretOnSave = false
                                                    feedbackMsg = "Restored built-in OAuth client."
                                                    errorMsg = null
                                                }
                                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                        )
                                    }
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        "Save",
                                        color = TodoBlue,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(GlassAccent)
                                            .clickable(enabled = !busy) {
                                                persistCustomConfig()
                                                feedbackMsg = "Saved OAuth client settings."
                                                errorMsg = null
                                            }
                                            .padding(horizontal = 14.dp, vertical = 10.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

/**
 * Modal sheet to add, test/discover tools on, or edit a remote MCP server (Streamable HTTP / SSE).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun McpServerSheet(
    initial: McpServerConfig?,
    onDismiss: () -> Unit,
    onSaved: (McpServerConfig) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serverId = remember(initial?.id) { initial?.id ?: UUID.randomUUID().toString() }
    val isEdit = initial != null

    var name by remember(serverId) { mutableStateOf(initial?.name.orEmpty()) }
    var url by remember(serverId) { mutableStateOf(initial?.url.orEmpty()) }
    var authType by remember(serverId) { mutableStateOf(initial?.authType ?: McpAuthType.NONE) }
    var headerName by remember(serverId) { mutableStateOf(initial?.headerName ?: "X-API-Key") }
    var tokenInput by remember(serverId) { mutableStateOf("") }
    var enabled by remember(serverId) { mutableStateOf(initial?.enabled ?: true) }
    var discoveredTools by remember(serverId) { mutableStateOf(initial?.cachedTools ?: emptyList()) }
    var lastSyncedAt by remember(serverId) { mutableStateOf(initial?.lastSyncedAt ?: 0L) }

    val existingSecret = remember(serverId, McpStore.version) { isEdit && McpStore.hasSecret(context, serverId) }
    val existingTail = remember(serverId, McpStore.version) { if (isEdit) McpStore.secretTail(context, serverId) else "" }

    var testing by remember { mutableStateOf(false) }
    var testOkMsg by remember { mutableStateOf<String?>(null) }
    var testErrorMsg by remember { mutableStateOf<String?>(initial?.lastError) }

    val cleanUrl = url.trim()
    val canSave = name.trim().isNotEmpty() &&
        (cleanUrl.startsWith("http://", ignoreCase = true) || cleanUrl.startsWith("https://", ignoreCase = true))

    fun candidateConfig(errorOverride: String? = null): McpServerConfig = McpServerConfig(
        id = serverId,
        name = name.trim().ifBlank { "MCP Server" },
        url = cleanUrl,
        authType = authType,
        headerName = headerName.trim().ifBlank { "X-API-Key" },
        enabled = enabled,
        cachedTools = discoveredTools,
        lastSyncedAt = lastSyncedAt,
        lastError = errorOverride
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        containerColor = GlassSheet.copy(alpha = 1f),
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 740.dp)
                .imePadding()
                .navigationBarsPadding()
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, top = 18.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(ZenIcon.Link, TodoBlue, 20.dp)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(
                        if (isEdit) "Edit MCP server" else "Add MCP server",
                        color = TodoText,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Remote Streamable HTTP or SSE JSON-RPC 2.0",
                        color = TodoMuted,
                        fontSize = 12.sp
                    )
                }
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
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudioFieldLabel("Name")
                    StudioTextField(
                        value = name,
                        onValueChange = { name = it },
                        placeholder = "e.g. GitHub, Notion, Home Server",
                        singleLine = true
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudioFieldLabel("Server URL")
                    StudioTextField(
                        value = url,
                        onValueChange = { url = it },
                        placeholder = "https://mcp.example.com/mcp",
                        singleLine = true,
                        keyboardType = KeyboardType.Uri
                    )
                }

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Auth", color = TodoText, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    WidgetPillChoice(
                        options = McpAuthType.entries.map { it to it.label },
                        selected = authType,
                        onSelect = { authType = it }
                    )
                }

                if (authType == McpAuthType.CUSTOM_HEADER) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        StudioFieldLabel("Header name")
                        StudioTextField(
                            value = headerName,
                            onValueChange = { headerName = it },
                            placeholder = "X-API-Key",
                            singleLine = true,
                            keyboardType = KeyboardType.Uri
                        )
                    }
                }

                if (authType != McpAuthType.NONE) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        StudioFieldLabel(
                            if (authType == McpAuthType.BEARER) "Bearer token" else "Header value"
                        )
                        StudioTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            placeholder = if (existingSecret && existingTail.isNotEmpty()) {
                                "Saved (••••$existingTail) — leave blank to keep"
                            } else if (existingSecret) {
                                "Saved — leave blank to keep"
                            } else {
                                "Paste secret token"
                            },
                            singleLine = true,
                            keyboardType = KeyboardType.Password,
                            password = true
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Enabled", color = TodoText, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        colors = studioSwitchColors()
                    )
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(TodoCardRaised)
                        .clickable(enabled = !testing && cleanUrl.isNotEmpty()) {
                            testing = true
                            testOkMsg = null
                            testErrorMsg = null
                            scope.launch {
                                val candidate = candidateConfig()
                                McpClient.testAndDiscover(
                                    context = context,
                                    server = candidate,
                                    secretOverride = tokenInput.trim().takeIf { it.isNotEmpty() }
                                ).fold(
                                    onSuccess = { tools ->
                                        discoveredTools = tools
                                        lastSyncedAt = System.currentTimeMillis()
                                        testOkMsg = if (tools.isEmpty()) {
                                            "Connected · Server returned 0 tools"
                                        } else {
                                            "Connected · ${tools.size} tool${if (tools.size == 1) "" else "s"} discovered"
                                        }
                                        testErrorMsg = null
                                    },
                                    onFailure = { err ->
                                        testOkMsg = null
                                        testErrorMsg = err.message ?: "Could not connect to MCP server."
                                    }
                                )
                                testing = false
                            }
                        }
                        .alpha(if (cleanUrl.isNotEmpty() && !testing) 1f else 0.55f)
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Glyph(ZenIcon.Sync, TodoBlue, 16.dp)
                    Text(
                        if (testing) "Connecting & listing tools…" else "Test & discover tools",
                        color = TodoText,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }

                testOkMsg?.let { ok ->
                    Text(ok, color = TodoBlue, fontSize = 12.5.sp, lineHeight = 17.sp)
                }
                testErrorMsg?.let { err ->
                    Text(err, color = Danger, fontSize = 12.5.sp, lineHeight = 17.sp)
                }

                if (discoveredTools.isNotEmpty()) {
                    Surface(
                        color = TodoCard,
                        shape = RoundedCornerShape(14.dp),
                        border = GlassStroke,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StudioFieldLabel("Discovered tools (${discoveredTools.size})")
                            discoveredTools.forEach { tool ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        tool.name,
                                        color = TodoText,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (tool.description.isNotBlank()) {
                                        Text(
                                            tool.description,
                                            color = TodoMuted,
                                            fontSize = 11.5.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (isEdit) {
                        Button(
                            onClick = {
                                McpStore.delete(context, serverId)
                                onDismiss()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TodoCardRaised,
                                contentColor = Danger
                            ),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("Delete", fontWeight = FontWeight.Medium)
                        }
                    }
                    Button(
                        onClick = {
                            val saved = candidateConfig(errorOverride = testErrorMsg)
                            val secretUpdate = when {
                                authType == McpAuthType.NONE -> ""
                                tokenInput.isNotBlank() -> tokenInput.trim()
                                else -> null
                            }
                            McpStore.upsert(context, saved, secretUpdate)
                            onSaved(saved)
                            onDismiss()
                        },
                        enabled = canSave,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TodoBlue,
                            contentColor = OnAccent,
                            disabledContainerColor = TodoCardRaised,
                            disabledContentColor = TodoMuted
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (isEdit) "Save server" else "Add server", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
