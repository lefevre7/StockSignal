package com.example.stocksignal.data.translation

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.benchmark
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class LlmBackend {
    CPU,
    GPU
}

data class LocalLlmRuntimeConfig(
    val modelPath: String,
    val backend: LlmBackend,
    val maxTokens: Int,
    val cacheDir: String? = null,
    /** [LocalModelSpec.enableYnnpack]: true for Bonsai's 2-bit files, null for LiteRT-LM's default. */
    val enableYnnpack: Boolean? = null
)

/** One run of LiteRT-LM's benchmark: a fixed prompt length read and a fixed answer length written. */
data class LlmBenchmark(
    val initSeconds: Double,
    val prefillTokensPerSecond: Double,
    val decodeTokensPerSecond: Double
)

/**
 * How one answer is sampled. [enableThinking] lets the model reason before it answers (Gemma 4); its thinking
 * tokens count toward [maxOutputTokens] (null = the runtime's default), so leave room for both.
 */
data class LlmSamplingConfig(
    val topK: Int,
    val topP: Double,
    val temperature: Double,
    val enableThinking: Boolean = false,
    val maxOutputTokens: Int? = null
)

interface LocalLlmRuntime {
    suspend fun generate(prompt: String, sampling: LlmSamplingConfig): String
    fun close()
}

interface LocalLlmRuntimeFactory {
    fun create(config: LocalLlmRuntimeConfig): LocalLlmRuntime

    /** Loads the model on [LocalLlmRuntimeConfig.backend], reads [prefillTokens] and writes [decodeTokens]: the speed test. */
    fun benchmark(config: LocalLlmRuntimeConfig, prefillTokens: Int, decodeTokens: Int): LlmBenchmark
}

/**
 * LiteRT-LM from the vendored `:litertlm` module (our build, arm64 only). A phone it can't load on (an x86 device, or
 * one with 16 KB memory pages: the library is aligned for 4 KB) gets an exception naming LiteRT, so
 * [LocalModelService] marks the model unusable there instead of the app crashing.
 */
class LiteRtLlmRuntimeFactory @Inject constructor() : LocalLlmRuntimeFactory {
    override fun create(config: LocalLlmRuntimeConfig): LocalLlmRuntime = loading { LiteRtLlmRuntime(config) }

    @OptIn(ExperimentalApi::class)
    override fun benchmark(config: LocalLlmRuntimeConfig, prefillTokens: Int, decodeTokens: Int): LlmBenchmark = loading {
        ExperimentalFlags.enableYnnpack = config.enableYnnpack
        val info = benchmark(
            modelPath = config.modelPath,
            backend = config.backend.toLiteRt(),
            prefillTokens = prefillTokens,
            decodeTokens = decodeTokens,
            cacheDir = config.cacheDir,
            maxNumTokens = config.maxTokens,
            // LiteRT-LM refuses speculative decoding with fixed benchmark sizes.
            speculativeDecodingConfig = SpeculativeDecodingConfig(SpeculativeDecodingMode.OFF)
        )
        LlmBenchmark(
            initSeconds = info.initTimeInSecond,
            prefillTokensPerSecond = info.lastPrefillTokensPerSecond,
            decodeTokensPerSecond = info.lastDecodeTokensPerSecond
        )
    }

    private fun <T> loading(block: () -> T): T = try {
        block()
    } catch (e: LinkageError) {
        throw IllegalStateException("LiteRT-LM couldn't load on this device: ${e.message}", e)
    }
}

private fun LlmBackend.toLiteRt(): Backend = when (this) {
    LlmBackend.CPU -> Backend.CPU()
    LlmBackend.GPU -> Backend.GPU()
}

@OptIn(ExperimentalApi::class)
private class LiteRtLlmRuntime(
    private val config: LocalLlmRuntimeConfig
) : LocalLlmRuntime {
    private val engine: Engine
    private var conversation: Conversation? = null
    private val lock = Mutex()

    init {
        Log.i(
            TAG,
            "Initializing LiteRT-LM engine (backend=${config.backend}, maxTokens=${config.maxTokens}, " +
                "ynnpack=${config.enableYnnpack})."
        )
        ExperimentalFlags.enableYnnpack = config.enableYnnpack
        val engineConfig = EngineConfig(
            modelPath = config.modelPath,
            backend = config.backend.toLiteRt(),
            maxNumTokens = config.maxTokens,
            cacheDir = config.cacheDir,
            // As measured: Gemma 4 E2B's drafter (multi-token prediction) stays off, so answers match the tests.
            speculativeDecodingConfig = SpeculativeDecodingConfig(SpeculativeDecodingMode.OFF)
        )
        engine = Engine(engineConfig)
        engine.initialize()
        Log.i(TAG, "LiteRT-LM engine initialized for ${config.modelPath}.")
    }

    override suspend fun generate(prompt: String, sampling: LlmSamplingConfig): String {
        return lock.withLock {
            Log.d(
                TAG,
                "Starting generation (promptChars=${prompt.length}, topK=${sampling.topK}, " +
                    "topP=${sampling.topP}, temp=${sampling.temperature}, backend=${config.backend})."
            )
            val startNs = System.nanoTime()
            val activeConversation = resetConversation(sampling)
            val output = StringBuilder()
            var lastChunk = ""
            var messageCount = 0
            suspendCancellableCoroutine { cont ->
                val completed = AtomicBoolean(false)
                cont.invokeOnCancellation {
                    try {
                        activeConversation.cancelProcess()
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to cancel LiteRT-LM conversation.", e)
                    }
                }
                activeConversation.sendMessageAsync(
                    Message.of(prompt),
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            messageCount += 1
                            val chunk = extractText(message)
                            if (chunk.isBlank()) {
                                Log.d(
                                    TAG,
                                    "LiteRT-LM message #$messageCount had no text content."
                                )
                                return
                            }
                            val appended = if (chunk.startsWith(lastChunk) && chunk.length > lastChunk.length) {
                                chunk.substring(lastChunk.length)
                            } else {
                                chunk
                            }
                            lastChunk = chunk
                            synchronized(output) {
                                output.append(appended)
                            }
                            if (Log.isLoggable(TAG, Log.VERBOSE)) {
                                Log.v(
                                    TAG,
                                    "LiteRT-LM chunk #$messageCount " +
                                        "(chunkChars=${chunk.length}, appendedChars=${appended.length})"
                                )
                            }
                        }

                        override fun onDone() {
                            if (completed.compareAndSet(false, true)) {
                                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                                Log.d(
                                    TAG,
                                    "LiteRT-LM generation done (messages=$messageCount, " +
                                        "outputChars=${output.length}, durationMs=$elapsedMs)."
                                )
                                cont.resume(output.toString())
                            }
                        }

                        override fun onError(throwable: Throwable) {
                            if (completed.compareAndSet(false, true)) {
                                Log.e(TAG, "LiteRT-LM inference error", throwable)
                                cont.resumeWithException(throwable)
                            }
                        }
                    }
                )
            }
        }.let { response ->
            if (response.isBlank()) {
                Log.w(TAG, "Streaming response empty; retrying with synchronous sendMessage.")
                return@let runCatching {
                    val fallbackConversation = resetConversation(sampling)
                    val message = fallbackConversation.sendMessage(Message.of(prompt))
                    val fallback = extractText(message)
                    if (fallback.isBlank()) {
                        Log.w(TAG, "Synchronous LiteRT-LM response was empty.")
                    } else {
                        Log.d(TAG, "Synchronous LiteRT-LM response chars=${fallback.length}.")
                    }
                    fallback
                }.getOrElse { error ->
                    Log.e(TAG, "Synchronous LiteRT-LM fallback failed.", error)
                    response
                }
            }
            response
        }
    }

    override fun close() {
        try {
            conversation?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close LiteRT-LM conversation.", e)
        } finally {
            conversation = null
        }
        try {
            engine.close()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close LiteRT-LM engine.", e)
        }
    }

    private fun resetConversation(sampling: LlmSamplingConfig): Conversation {
        conversation?.close()
        val samplerConfig = SamplerConfig(
            topK = sampling.topK,
            topP = sampling.topP,
            temperature = sampling.temperature
        )
        conversation = engine.createConversation(
            ConversationConfig(
                samplerConfig = samplerConfig,
                maxOutputToken = sampling.maxOutputTokens,
                thinkingConfig = ThinkingConfig(enableThinking = sampling.enableThinking)
            )
        )
        return conversation!!
    }

    private fun extractText(message: Message): String {
        val contents = message.contents.contents
        if (contents.isEmpty()) return ""
        val text = StringBuilder()
        contents.forEach { content ->
            when (content) {
                is Content.Text -> text.append(content.text)
                else -> {
                    if (Log.isLoggable(TAG, Log.DEBUG)) {
                        Log.d(TAG, "Ignoring non-text content: ${content::class.java.simpleName}")
                    }
                }
            }
        }
        return text.toString()
    }

    companion object {
        private const val TAG = "LiteRtLlmRuntime"
    }
}
