package com.anmol.daymark

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.OverloadedException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Claude through Anthropic's Java SDK, streamed so long replies arrive as they are written. */
internal object ClaudeCloud {
    private var client: com.anthropic.client.AnthropicClient? = null
    private var clientKey: String? = null

    @Synchronized
    private fun client(key: String): com.anthropic.client.AnthropicClient {
        if (clientKey != key) {
            client?.close()
            client = AnthropicOkHttpClient.builder().apiKey(key).build()
            clientKey = key
        }
        return client!!
    }

    suspend fun stream(
        key: String, model: String, system: String, turns: List<AiTurn>, maxTokens: Int, effort: AiEffort, onText: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(maxTokens.toLong())
            .system(system)
            .outputConfig(BetaOutputConfig.builder().effort(if (effort == AiEffort.LOW) BetaOutputConfig.Effort.LOW else BetaOutputConfig.Effort.MEDIUM).build())
            .apply {
                turns.forEach { if (it.fromUser) addUserMessage(it.text) else addAssistantMessage(it.text) }
                // If a safety check declines the request, let the API retry it on a suitable model instead of stopping.
                // (Only the larger current models have a server-side fallback.)
                if (FallbackModels.any { model.startsWith(it) }) addBeta("server-side-fallback-2026-07-01").fallbacksDefault()
            }
            .build()
        val reply = StringBuilder()
        var stop: BetaStopReason? = null
        try {
            client(key).beta().messages().createStreaming(params).use { response ->
                val events = response.stream().iterator()
                while (events.hasNext()) {
                    currentCoroutineContext().ensureActive()
                    val event = events.next()
                    event.contentBlockDelta().flatMap { it.delta().text() }.ifPresent { delta ->
                        reply.append(delta.text())
                        onText(delta.text())
                    }
                    event.messageDelta().flatMap { it.delta().stopReason() }.ifPresent { stop = it }
                }
            }
        } catch (e: UnauthorizedException) {
            throw AiException("Claude didn't accept that API key. Check it in Settings › AI.")
        } catch (e: PermissionDeniedException) {
            throw AiException("This API key can't use $model. Pick another model in Settings › AI.")
        } catch (e: RateLimitException) {
            throw AiException("Too many requests for now. Try again in a minute.")
        } catch (e: OverloadedException) {
            throw AiException("Claude is busy right now. Try again shortly.")
        } catch (e: AnthropicServiceException) {
            throw AiException(e.apiMessage().orElse(null)?.let { "Claude: $it" } ?: "Claude couldn't answer (error ${e.statusCode()}).")
        } catch (e: AnthropicIoException) {
            throw AiException("Couldn't reach Claude. Check your connection.")
        }
        if (stop == BetaStopReason.REFUSAL && reply.isBlank()) throw AiException("Claude declined to answer this one.")
        reply.toString()
    }

    private val FallbackModels = listOf("claude-opus-5", "claude-sonnet-5-5", "claude-fable-5")

    /** The Claude models this key can use, newest first (as the API lists them). */
    suspend fun models(key: String): List<String> = withContext(Dispatchers.IO) {
        try {
            client(key).models().list().autoPager().asSequence().map { it.id() }.toList()
        } catch (e: UnauthorizedException) {
            throw AiException("Anthropic didn't accept that API key.")
        } catch (e: AnthropicServiceException) {
            throw AiException(e.apiMessage().orElse(null) ?: "Anthropic couldn't list models (error ${e.statusCode()}).")
        } catch (e: AnthropicIoException) {
            throw AiException("Couldn't reach Anthropic. Check your connection.")
        }
    }
}

/**
 * Any server that speaks the OpenAI chat-completions API: OpenAI itself, OpenRouter, Groq, or Ollama / LM Studio on a
 * computer at home. Plain HTTP with server-sent events, so it needs no extra library.
 */
internal object OpenAiCompatible {
    suspend fun stream(
        baseUrl: String, model: String, key: String?, system: String, turns: List<AiTurn>, maxTokens: Int, onText: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        turns.forEach { messages.put(JSONObject().put("role", if (it.fromUser) "user" else "assistant").put("content", it.text)) }
        val body = JSONObject().put("model", model).put("messages", messages).put("stream", true).put("max_tokens", maxTokens)
        val url = base(baseUrl) + "/chat/completions"
        val connection = try { URL(url).openConnection() as HttpURLConnection } catch (e: Exception) { throw AiException("That server address doesn't look right.") }
        val reply = StringBuilder()
        try {
            runInterruptible {
                connection.requestMethod = "POST"
                connection.connectTimeout = 15_000
                connection.readTimeout = 120_000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "text/event-stream")
                if (!key.isNullOrBlank()) connection.setRequestProperty("Authorization", "Bearer $key")
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = connection.responseCode
                if (code !in 200..299) {
                    val detail = runCatching { JSONObject(connection.errorStream.bufferedReader().readText()).optJSONObject("error")?.optString("message") }.getOrNull()
                    throw AiException(when (code) {
                        401, 403 -> "The server didn't accept that key."
                        404 -> "The server doesn't know that model or address."
                        429 -> "Too many requests for now. Try again in a minute."
                        else -> detail?.takeIf { it.isNotBlank() } ?: "The server couldn't answer (error $code)."
                    })
                }
                connection.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        val delta = runCatching {
                            JSONObject(data).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.optString("content", "")
                        }.getOrNull().orEmpty()
                        if (delta.isNotEmpty()) { reply.append(delta); onText(delta) }
                    }
                }
            }
        } catch (e: AiException) {
            throw e
        } catch (e: java.io.IOException) {
            if (!currentCoroutineContext().isActive) throw kotlinx.coroutines.CancellationException()
            throw AiException("Couldn't reach the server. Check the address and your connection.")
        } finally {
            connection.disconnect()
        }
        reply.toString()
    }

    /** Turns what the user typed or pasted into the API's base address. */
    fun base(url: String) = url.trim().trimEnd('/').removeSuffix("/chat/completions").removeSuffix("/models").trimEnd('/')

    /** Model ids from GET /models, leaving out ones that can't chat (embeddings, speech, images, moderation). */
    suspend fun models(baseUrl: String, key: String?): List<String> = withContext(Dispatchers.IO) {
        val connection = try { URL(base(baseUrl) + "/models").openConnection() as HttpURLConnection } catch (e: Exception) { throw AiException("That server address doesn't look right.") }
        try {
            runInterruptible {
                connection.connectTimeout = 10_000
                connection.readTimeout = 20_000
                if (!key.isNullOrBlank()) connection.setRequestProperty("Authorization", "Bearer $key")
                when (val code = connection.responseCode) {
                    in 200..299 -> Unit
                    401, 403 -> throw AiException("The service didn't accept that key.")
                    else -> throw AiException("Couldn't list models (error $code).")
                }
                val root = JSONObject(connection.inputStream.bufferedReader().readText())
                val data = root.optJSONArray("data") ?: root.optJSONArray("models") ?: JSONArray()
                val skip = Regex("embed|whisper|tts|audio|transcri|dall-e|image|moderation|rerank|guard|realtime|vision-only", RegexOption.IGNORE_CASE)
                List(data.length()) { i -> data.optJSONObject(i)?.optString("id").orEmpty().ifBlank { data.optJSONObject(i)?.optString("name").orEmpty() }.removePrefix("models/") }
                    .filter { it.isNotBlank() && !skip.containsMatchIn(it) }
                    .distinct()
                    .sortedBy { it.lowercase() }
            }
        } catch (e: AiException) {
            throw e
        } catch (e: java.io.IOException) {
            throw AiException("Couldn't reach ${base(baseUrl)}. Check the address" + (if (baseUrl.startsWith("http://")) " and that the app or server is running." else " and your connection."))
        } catch (e: org.json.JSONException) {
            throw AiException("That address didn't answer like an OpenAI-style API.")
        } finally {
            connection.disconnect()
        }
    }
}
