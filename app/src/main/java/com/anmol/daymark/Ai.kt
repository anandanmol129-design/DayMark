package com.anmol.daymark

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Settings › AI. It's off until the user turns it on, and then runs one of two ways:
 *  - [AiMode.CLOUD]: a provider from [AiProvider] with the user's own key. Anthropic goes through its SDK (AiCloud.kt);
 *    the rest speak the OpenAI chat API, including AI apps and servers running on the phone or a home computer.
 *  - [AiMode.LOCAL]: a model downloaded to the phone and run by LiteRT-LM (see AiLocal.kt). Nothing leaves the phone.
 *
 * Everything above this layer (the Today brief, the note assistant) only calls [Ai.stream], so adding tools later
 * (creating tasks and events) means extending the turn list, not the screens.
 */
internal enum class AiMode(val label: String) { OFF("Off"), CLOUD("Cloud"), LOCAL("On phone") }

/**
 * The services offered in Settings › AI › Provider, like the provider list in other AI apps: pick one, paste a key,
 * pick a model from the list the service returns. [baseUrl] is the OpenAI-style endpoint (unused for Anthropic).
 */
internal enum class AiProvider(
    val label: String,
    val baseUrl: String,
    val keyPage: String = "",
    val keyHint: String = "Paste your API key",
    val needsKey: Boolean = true,
    /** The address can be changed (servers on your own devices, or a custom one). */
    val editableUrl: Boolean = false,
    val note: String = "",
    /** Offered when the model list can't be fetched. */
    val fallbackModels: List<String> = emptyList()
) {
    ANTHROPIC("Anthropic (Claude)", "https://api.anthropic.com", "console.anthropic.com/settings/keys", "sk-ant-…",
        fallbackModels = listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5")),
    OPENAI("OpenAI", "https://api.openai.com/v1", "platform.openai.com/api-keys", "sk-…"),
    GEMINI("Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "aistudio.google.com/apikey", "AIza…"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "openrouter.ai/keys", "sk-or-…", note = "One key for models from many companies."),
    GROQ("Groq", "https://api.groq.com/openai/v1", "console.groq.com/keys", "gsk_…"),
    NVIDIA("NVIDIA", "https://integrate.api.nvidia.com/v1", "build.nvidia.com", "nvapi-…"),
    MISTRAL("Mistral", "https://api.mistral.ai/v1", "console.mistral.ai/api-keys"),
    DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1", "platform.deepseek.com/api_keys", "sk-…"),
    XAI("xAI (Grok)", "https://api.x.ai/v1", "console.x.ai", "xai-…"),
    TOGETHER("Together AI", "https://api.together.xyz/v1", "api.together.ai/settings/api-keys"),
    PHONE_APP("AI app on this phone", "http://127.0.0.1:11434/v1", needsKey = false, editableUrl = true,
        note = "Another app on this phone that runs models and offers an OpenAI-style server, such as Ollama or llama.cpp's server in Termux. Keep that app running while you use Daymark's assistant."),
    HOME_SERVER("Computer on my Wi-Fi", "http://192.168.1.20:11434/v1", needsKey = false, editableUrl = true,
        note = "Ollama, LM Studio or a similar server on a computer on the same network. Use the computer's address."),
    CUSTOM("Custom (OpenAI-style)", "", needsKey = false, editableUrl = true,
        note = "Any service with an OpenAI-style chat API. Add the key if it needs one.");

    val usesSdk get() = this == ANTHROPIC
}

/** When the Today brief is written: never, when you tap it, or by itself when Today opens. */
internal enum class BriefMode(val label: String) { OFF("Off"), TAP("On tap"), AUTO("Automatic") }

/** How hard the model should think. Cloud only; a local model ignores it. */
internal enum class AiEffort { LOW, MEDIUM }

/** One message in a conversation with the model. */
internal data class AiTurn(val fromUser: Boolean, val text: String)

internal class AiException(message: String) : Exception(message)

internal object Ai {
    private const val PREFS = "daymark_ai"
    private var loaded = false

    var mode by mutableStateOf(AiMode.OFF); private set
    var provider by mutableStateOf(AiProvider.ANTHROPIC); private set
    var localModelId by mutableStateOf(""); private set
    var brief by mutableStateOf(BriefMode.TAP); private set
    /** Bumped whenever a provider's key, model or address changes, so screens re-read them. */
    var version by mutableStateOf(0); private set

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        migrate(context)
        val p = prefs(context)
        mode = AiMode.entries.firstOrNull { it.name == p.getString("mode", null) } ?: AiMode.OFF
        provider = AiProvider.entries.firstOrNull { it.name == p.getString("cloud_provider", null) } ?: AiProvider.ANTHROPIC
        localModelId = p.getString("local_model", "").orEmpty()
        brief = BriefMode.entries.firstOrNull { it.name == p.getString("brief", null) } ?: BriefMode.TAP
    }

    /** Test build 45 kept "Claude" or "Other" with a typed address; carry those settings over to the provider list. */
    private fun migrate(context: Context) {
        val p = prefs(context)
        if (p.contains("cloud_provider") || !p.contains("provider")) return
        val edit = p.edit()
        if (p.getString("provider", null) == "CUSTOM") {
            val url = p.getString("custom_url", "").orEmpty().trim().removeSuffix("/").removeSuffix("/chat/completions")
            val preset = AiProvider.entries.firstOrNull { it.baseUrl.isNotBlank() && !it.editableUrl && url.startsWith(it.baseUrl) } ?: AiProvider.CUSTOM
            edit.putString("cloud_provider", preset.name)
            if (preset.editableUrl) edit.putString("url_" + preset.name, url)
            p.getString("custom_model", null)?.takeIf { it.isNotBlank() }?.let { edit.putString("model_" + preset.name, it) }
            p.getString("key_custom", null)?.let { edit.putString("key_" + preset.name, it) }
        } else {
            edit.putString("cloud_provider", AiProvider.ANTHROPIC.name)
            val old = mapOf("OPUS" to "claude-opus-5-5", "SONNET" to "claude-sonnet-5-5", "HAIKU" to "claude-haiku-5-5")
            edit.putString("model_ANTHROPIC", old[p.getString("claude_model", "OPUS")] ?: "claude-opus-5-5")
            p.getString("key_claude", null)?.let { edit.putString("key_ANTHROPIC", it) }
        }
        edit.remove("provider").remove("custom_url").remove("custom_model").remove("key_custom").remove("key_claude").remove("claude_model").apply()
    }

    fun setMode(context: Context, value: AiMode) { mode = value; prefs(context).edit().putString("mode", value.name).apply() }
    fun setProvider(context: Context, value: AiProvider) { provider = value; prefs(context).edit().putString("cloud_provider", value.name).apply(); version++ }
    fun setLocalModel(context: Context, id: String) { localModelId = id; prefs(context).edit().putString("local_model", id).apply() }
    fun setBrief(context: Context, value: BriefMode) { brief = value; prefs(context).edit().putString("brief", value.name).apply() }

    fun model(context: Context, p: AiProvider = provider): String =
        prefs(context).getString("model_" + p.name, null) ?: if (p == AiProvider.ANTHROPIC) "claude-opus-5-5" else ""
    fun setModel(context: Context, p: AiProvider, id: String) { prefs(context).edit().putString("model_" + p.name, id.trim()).apply(); version++ }

    fun url(context: Context, p: AiProvider = provider): String =
        (if (p.editableUrl) prefs(context).getString("url_" + p.name, null) else null) ?: p.baseUrl
    fun setUrl(context: Context, p: AiProvider, url: String) { prefs(context).edit().putString("url_" + p.name, url.trim()).apply(); version++ }

    /** The model list a provider returned last time, so the picker opens straight away. */
    fun cachedModels(context: Context, p: AiProvider): List<String> = runCatching {
        JSONArray(prefs(context).getString("models_" + p.name, "[]")).let { a -> List(a.length()) { a.getString(it) } }
    }.getOrDefault(emptyList())
    fun cacheModels(context: Context, p: AiProvider, ids: List<String>) =
        prefs(context).edit().putString("models_" + p.name, JSONArray(ids).toString()).apply()

    fun hasKey(context: Context, p: AiProvider = provider) = prefs(context).contains("key_" + p.name)
    fun saveKey(context: Context, p: AiProvider, key: String) {
        val clean = key.trim()
        if (clean.isEmpty()) prefs(context).edit().remove("key_" + p.name).remove("models_" + p.name).apply()
        else prefs(context).edit().putString("key_" + p.name, KeyVault.seal(clean)).apply()
        version++
    }
    fun key(context: Context, p: AiProvider = provider): String? = prefs(context).getString("key_" + p.name, null)?.let { KeyVault.open(it) }
    /** The last four characters of the saved key, to show which one is saved. */
    fun keyTail(context: Context, p: AiProvider): String = key(context, p)?.takeLast(4).orEmpty()

    /** Whether the assistant can run right now, and if not, what to tell the user. */
    fun problem(context: Context): String? {
        load(context)
        return when (mode) {
            AiMode.OFF -> "AI is off. Turn it on in Settings › AI."
            AiMode.CLOUD -> when {
                url(context).isBlank() -> "Add the server address in Settings › AI."
                provider.needsKey && !hasKey(context) -> "Add your ${provider.label} API key in Settings › AI."
                model(context).isBlank() -> "Pick a model in Settings › AI."
                else -> null
            }
            AiMode.LOCAL -> {
                val model = LocalModels.byId(localModelId)
                when {
                    model == null -> "Download a model in Settings › AI."
                    // status() also moves a download that finished while Settings was closed into place.
                    LocalModels.status(context, model) != LocalModels.Status.Ready -> "${model.name} isn't downloaded yet. Finish it in Settings › AI."
                    else -> null
                }
            }
        }
    }

    val enabled get() = mode != AiMode.OFF
    /** Whether text leaves the phone. Private notes are only ever given to a model on the phone. */
    val sendsOffPhone get() = mode == AiMode.CLOUD && provider != AiProvider.PHONE_APP

    /** A short name for where answers come from, e.g. "claude-opus-5-5 · Anthropic (Claude)". */
    fun sourceLabel(context: Context): String = when (mode) {
        AiMode.OFF -> ""
        AiMode.CLOUD -> model(context).substringAfterLast('/').ifBlank { "No model" } + " · " + provider.label
        AiMode.LOCAL -> (LocalModels.byId(localModelId)?.name ?: "Local model") + " on this phone"
    }

    /**
     * Runs [system] + [turns] through whichever model is set up, calling [onText] with each piece of the reply as it
     * arrives (on a background thread), and returns the whole reply. Throws [AiException] with a message fit to show.
     */
    suspend fun stream(
        context: Context,
        system: String,
        turns: List<AiTurn>,
        maxTokens: Int = 2000,
        effort: AiEffort = AiEffort.LOW,
        /** Progress of an on-phone model (loading, reading, writing, and how it went); cloud replies don't report it. */
        onStatus: (AiStatus) -> Unit = {},
        onText: (String) -> Unit = {}
    ): String {
        problem(context)?.let { throw AiException(it) }
        return when (mode) {
            AiMode.CLOUD -> if (provider.usesSdk) ClaudeCloud.stream(key(context)!!, model(context), system, turns, maxTokens, effort, onText)
                else OpenAiCompatible.stream(url(context), model(context), key(context), system, turns, maxTokens, onText)
            AiMode.LOCAL -> LocalAi.stream(context, LocalModels.byId(localModelId)!!, system, turns, maxTokens, onText, onStatus)
            AiMode.OFF -> throw AiException("AI is off.")
        }
    }

    /** The chat models [p] offers with the saved key, newest first where the service says. */
    suspend fun listModels(context: Context, p: AiProvider): List<String> =
        if (p.usesSdk) ClaudeCloud.models(key(context, p) ?: throw AiException("Paste your API key first."))
        else OpenAiCompatible.models(url(context, p), key(context, p))
}

/**
 * Keeps API keys encrypted with a key that never leaves Android's keystore, so the stored text is useless if copied
 * off the phone. (Daymark's backups don't include settings, and Android's own app backup is turned off.)
 */
internal object KeyVault {
    private const val ALIAS = "daymark_ai_keys"

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    fun seal(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()) }
        val sealed = cipher.iv + cipher.doFinal(plain.toByteArray())
        return Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    fun open(stored: String): String? = runCatching {
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, bytes, 0, 12))
        String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }.getOrNull()
}
