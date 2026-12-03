package com.anmol.daymark

import android.app.ActivityManager
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A model Daymark can download and run on the phone. All are text models in LiteRT-LM's format from the
 * litert-community collection on Hugging Face, Apache-2.0 licensed and downloadable without an account.
 *
 * [minRamGb] is compared with the memory Android reports, which is a little under what the phone is sold with
 * (an 8 GB phone reports about 7.4).
 */
internal data class LocalModel(
    val id: String,
    val name: String,
    val repo: String,
    val file: String,
    val bytes: Long,
    val minRamGb: Double,
    val contextTokens: Int,
    val note: String,
    /** Its runtime keeps state between conversations, so it gets a fresh engine for each one (see the model card). */
    val freshEngine: Boolean = false,
    /** Runs on the CPU only: this file's GPU path is slow to start and memory-hungry on LiteRT-LM 0.19 (see the model card). */
    val cpuOnly: Boolean = false
) {
    val url get() = "https://huggingface.co/$repo/resolve/main/$file"
}

internal object LocalModels {
    val all = listOf(
        LocalModel(
            "qwen3.5-0.8b", "Qwen 3.5 0.8B", "litert-community/Qwen3.5-0.8B", "Qwen3.5-0.8B_int8.litertlm",
            964_657_152, 2.5, 4096, "Small and quick. Good for short summaries; weaker at long notes.", freshEngine = true, cpuOnly = true
        ),
        LocalModel(
            "gemma-4-e2b", "Gemma 4 E2B", "litert-community/gemma-4-E2B-it-litert-lm", "gemma-4-E2B-it.litertlm",
            2_588_147_712, 5.0, 8192, "Google's on-device model. Clear summaries and answers on most phones."
        ),
        LocalModel(
            "gemma-4-e4b", "Gemma 4 E4B", "litert-community/gemma-4-E4B-it-litert-lm", "gemma-4-E4B-it.litertlm",
            3_659_530_240, 9.0, 8192, "The larger Gemma. Best writing and reasoning, for phones with 12 GB or more."
        )
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }

    private fun dir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply { mkdirs() }
    fun file(context: Context, model: LocalModel) = File(dir(context), model.file)
    private fun partial(context: Context, model: LocalModel) = File(dir(context), model.file + ".part")
    fun isDownloaded(context: Context, model: LocalModel) = file(context, model).let { it.exists() && it.length() == model.bytes }

    /** The best model this phone can run comfortably. */
    fun recommended(hardware: PhoneHardware) = all.lastOrNull { hardware.ramGb >= it.minRamGb } ?: all.first()

    // ---- Downloads, through Android's download manager so they carry on in the background and resume after drops.

    private fun prefs(context: Context) = context.getSharedPreferences("daymark_ai", Context.MODE_PRIVATE)
    private fun downloads(context: Context) = context.getSystemService(DownloadManager::class.java)

    fun startDownload(context: Context, model: LocalModel) {
        cancelDownload(context, model)
        val request = DownloadManager.Request(Uri.parse(model.url))
            .setTitle("${model.name} for Daymark")
            .setDescription("On-device AI model")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationUri(Uri.fromFile(partial(context, model)))
            .setAllowedOverMetered(true)
        val id = downloads(context).enqueue(request)
        prefs(context).edit().putLong("download_" + model.id, id).apply()
    }

    fun cancelDownload(context: Context, model: LocalModel) {
        val id = prefs(context).getLong("download_" + model.id, -1)
        if (id >= 0) runCatching { downloads(context).remove(id) }
        prefs(context).edit().remove("download_" + model.id).apply()
        partial(context, model).delete()
    }

    fun delete(context: Context, model: LocalModel) {
        cancelDownload(context, model)
        LocalAi.release()
        file(context, model).delete()
    }

    sealed interface Status {
        data object None : Status
        data class Running(val done: Long, val total: Long, val waiting: String?) : Status
        data class Failed(val reason: String) : Status
        data object Ready : Status
    }

    /** Where [model]'s download stands; moves a finished download into place. */
    fun status(context: Context, model: LocalModel): Status {
        if (isDownloaded(context, model)) return Status.Ready
        val id = prefs(context).getLong("download_" + model.id, -1)
        if (id < 0) return Status.None
        val cursor = downloads(context).query(DownloadManager.Query().setFilterById(id)) ?: return Status.None
        cursor.use { c ->
            if (!c.moveToFirst()) { prefs(context).edit().remove("download_" + model.id).apply(); return Status.None }
            val state = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)).takeIf { it > 0 } ?: model.bytes
            val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            return when (state) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val part = partial(context, model)
                    val target = file(context, model)
                    prefs(context).edit().remove("download_" + model.id).apply()
                    if (part.length() == model.bytes && part.renameTo(target)) Status.Ready
                    else { part.delete(); Status.Failed("The download was incomplete. Try again.") }
                }
                DownloadManager.STATUS_FAILED -> {
                    prefs(context).edit().remove("download_" + model.id).apply()
                    partial(context, model).delete()
                    Status.Failed(if (reason == DownloadManager.ERROR_INSUFFICIENT_SPACE) "Not enough free space." else "The download stopped. Try again.")
                }
                DownloadManager.STATUS_PAUSED -> Status.Running(done, total, when (reason) {
                    DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "Waiting for a connection"
                    DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "Waiting for Wi-Fi"
                    else -> "Paused, will retry"
                })
                DownloadManager.STATUS_PENDING -> Status.Running(done, total, "Starting…")
                else -> Status.Running(done, total, null)
            }
        }
    }
}

/** What an on-phone model is doing right now, for the status line under a reply (see AiStatusLine). */
internal sealed interface AiStatus {
    /** Loading the model into memory; [since] is when it started (elapsedRealtime). */
    data class Loading(val model: String, val backend: String, val since: Long, val retry: Boolean = false) : AiStatus
    /** Reading the prompt (prefill) before the first word comes out. */
    data class Reading(val approxTokens: Int, val since: Long) : AiStatus
    data class Writing(val tokens: Int, val tokensPerSecond: Double) : AiStatus
    data class Done(val stats: AiStats) : AiStatus
}

/** How a finished on-phone reply went. [loadMs] is null when the model was already loaded. */
internal data class AiStats(
    val backend: String,
    val loadMs: Long?,
    val firstTokenMs: Long,
    val promptTokens: Int?,
    val replyTokens: Int,
    val prefillPerSecond: Double?,
    val decodePerSecond: Double
)

/** What the phone has to run a model with, shown in Settings › AI to explain the recommendation. */
internal data class PhoneHardware(val ramGb: Double, val chip: String, val freeBytes: Long, val cores: Int) {
    companion object {
        fun read(context: Context): PhoneHardware {
            val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
            val chip = listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL).filter { it.isNotBlank() && it != Build.UNKNOWN }.joinToString(" ")
                .ifBlank { Build.HARDWARE }
            val free = runCatching { StatFs((context.getExternalFilesDir(null) ?: context.filesDir).path).availableBytes }.getOrDefault(0L)
            return PhoneHardware(memory.totalMem / 1e9, chip, free, Runtime.getRuntime().availableProcessors())
        }
    }
}

/**
 * Runs a downloaded model with LiteRT-LM. The engine takes a few seconds to load, so it is kept for a couple of minutes
 * after a reply and then let go to give the memory back.
 *
 * It tries the GPU first (through the phone's OpenCL driver, declared in the manifest) and falls back to the CPU if the
 * GPU fails at any point, remembering that for the model so the next run starts on the CPU straight away. The CPU gets
 * at most four threads so the rest of the phone stays responsive while it works.
 */
internal object LocalAi {
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var engine: Engine? = null
    private var engineKey: String? = null
    private var idle: Job? = null
    private const val TIME_LIMIT_MS = 240_000L
    /** The backend the current engine runs on, for Settings' test line. */
    var backendLabel: String = ""; private set

    private fun prefs(context: Context) = context.getSharedPreferences("daymark_ai", Context.MODE_PRIVATE)
    private fun gpuFailed(context: Context, model: LocalModel) = prefs(context).getBoolean("gpu_failed_" + model.id, false)
    private fun useGpu(context: Context, model: LocalModel) = !model.cpuOnly && !gpuFailed(context, model)

    private fun open(context: Context, model: LocalModel, gpu: Boolean, retry: Boolean, onStatus: (AiStatus) -> Unit): Pair<Engine, Long?> {
        val path = LocalModels.file(context, model).absolutePath
        val key = path + gpu
        engine?.let { if (engineKey == key && !model.freshEngine) return it to null }
        release()
        val started = android.os.SystemClock.elapsedRealtime()
        onStatus(AiStatus.Loading(model.name, if (gpu) "GPU" else "CPU", started, retry))
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val backend = if (gpu) Backend.GPU() else Backend.CPU(threads, null)
        val created = Engine(EngineConfig(path, backend, null, null, model.contextTokens, null, context.cacheDir.absolutePath))
        created.initialize()
        engine = created; engineKey = key; backendLabel = if (gpu) "GPU" else "CPU"
        return created to android.os.SystemClock.elapsedRealtime() - started
    }

    fun release() {
        runCatching { engine?.close() }
        engine = null
        engineKey = null
    }

    private suspend fun run(
        context: Context, model: LocalModel, gpu: Boolean, retry: Boolean, system: String, turns: List<AiTurn>, maxTokens: Int,
        onText: (String) -> Unit, onStatus: (AiStatus) -> Unit
    ): String =
        withContext(Dispatchers.IO) {
            val (engine, loadMs) = open(context, model, gpu, retry, onStatus)
            val history = turns.dropLast(1).map { if (it.fromUser) Message.user(it.text) else Message.model(it.text) }
            val config = ConversationConfig(
                systemInstruction = Contents.of(system),
                initialMessages = history,
                samplerConfig = SamplerConfig(40, 0.95, 0.4, 0),
                maxOutputToken = maxTokens,
                thinkingConfig = ThinkingConfig(false)
            )
            val reply = StringBuilder()
            val promptChars = system.length + turns.sumOf { it.text.length }
            val sent = android.os.SystemClock.elapsedRealtime()
            onStatus(AiStatus.Reading(promptChars / 4, sent))
            var firstAt = 0L
            var pieces = 0 // LiteRT-LM streams about one token per message
            var lastReport = 0L
            engine.createConversation(config).use { conversation ->
                try {
                    conversation.sendMessageAsync(turns.last().text).collect { message ->
                        val piece = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                        if (piece.isEmpty()) return@collect
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (firstAt == 0L) firstAt = now
                        pieces++
                        reply.append(piece); onText(piece)
                        if (now - lastReport >= 250 || pieces == 1) {
                            lastReport = now
                            onStatus(AiStatus.Writing(pieces, if (now > firstAt) (pieces - 1) * 1000.0 / (now - firstAt) else 0.0))
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    runCatching { conversation.cancelProcess() }
                    throw e
                }
                val end = android.os.SystemClock.elapsedRealtime()
                val firstMs = (if (firstAt == 0L) end else firstAt) - sent
                // The conversation's token count covers the prompt and the reply, so the prompt is what's left.
                val prompt = runCatching { conversation.getTokenCount() - pieces }.getOrNull()?.takeIf { it > 0 }
                onStatus(AiStatus.Done(AiStats(
                    backend = if (gpu) "GPU" else "CPU",
                    loadMs = loadMs,
                    firstTokenMs = firstMs,
                    promptTokens = prompt,
                    replyTokens = pieces,
                    prefillPerSecond = prompt?.let { if (firstMs > 0) it * 1000.0 / firstMs else null },
                    decodePerSecond = if (end > firstAt && firstAt > 0) (pieces - 1).coerceAtLeast(0) * 1000.0 / (end - firstAt) else 0.0
                )))
            }
            reply.toString()
        }

    suspend fun stream(
        context: Context, model: LocalModel, system: String, turns: List<AiTurn>, maxTokens: Int,
        onText: (String) -> Unit, onStatus: (AiStatus) -> Unit = {}
    ): String =
        lock.withLock {
            idle?.cancel()
            try {
                kotlinx.coroutines.withTimeout(TIME_LIMIT_MS) {
                    val gpu = useGpu(context, model)
                    try {
                        run(context, model, gpu, false, system, turns, maxTokens, onText, onStatus)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (!gpu) throw e
                        // The GPU failed (often no usable OpenCL driver): note it and answer on the CPU instead.
                        prefs(context).edit().putBoolean("gpu_failed_" + model.id, true).apply()
                        release()
                        run(context, model, false, true, system, turns, maxTokens, onText, onStatus)
                    }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                release()
                throw AiException("${model.name} took too long on this phone. Try a smaller model, or a cloud one.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                release()
                throw AiException("${model.name} stopped: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                idle = scope.launch { delay(120_000); lock.withLock { release() } }
            }
        }

    /** Forget a GPU failure, e.g. after an app update that may fix it. */
    fun retryGpu(context: Context) = prefs(context).edit().apply {
        LocalModels.all.forEach { remove("gpu_failed_" + it.id) }
    }.apply()
}
