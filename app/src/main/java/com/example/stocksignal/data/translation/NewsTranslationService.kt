package com.example.stocksignal.data.translation

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.storage.StorageManager
import android.util.Log
import com.example.stocksignal.core.ExternalExecutionGate
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Downloads, checks and runs the on-device model ([LocalModelSpec], Gemma 4 E2B since 2026-12-16) for the AI score.
 *
 * - The download is pinned: size and SHA-256 must match, and an interrupted download resumes from its `.part` file.
 * - A checked file is remembered (size, time, hash) so the 2.6 GB file isn't hashed again at every app start.
 * - The GPU is tried first, then the CPU. A GPU start that never returned (a native crash takes the process down
 *   before any catch) leaves a mark beside the model, and the GPU is not tried again for it.
 */
@Singleton
class NewsTranslationService internal constructor(
    private val context: Context,
    private val runtimeFactory: LocalLlmRuntimeFactory,
    private val executionGate: ExternalExecutionGate,
    private val modelSpec: LocalModelSpec,
    /** Tests decide whether the GPU is offered; the app checks for an emulator and OpenCL. */
    private val gpuSupportedOverride: (() -> Boolean)?
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        runtimeFactory: LocalLlmRuntimeFactory,
        executionGate: ExternalExecutionGate,
        modelSpec: LocalModelSpec
    ) : this(context, runtimeFactory, executionGate, modelSpec, gpuSupportedOverride = null)

    private val storageManager: StorageManager by lazy {
        context.getSystemService(StorageManager::class.java)
    }
    private val connectivityManager: ConnectivityManager by lazy {
        context.getSystemService(ConnectivityManager::class.java)
    }
    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
    private val checkPrefs by lazy { context.getSharedPreferences(CHECK_PREFS, Context.MODE_PRIVATE) }
    private val localModelDir: File by lazy { File(context.filesDir, LOCAL_MODEL_DIR_NAME) }
    private val modelFile: File by lazy { File(localModelDir, modelSpec.fileName) }
    private val partFile: File by lazy { File(localModelDir, "${modelSpec.fileName}.part") }
    private val runtimeCacheDir: File by lazy { File(localModelDir, RUNTIME_CACHE_DIR_NAME) }
    private val gpuStartingMark: File by lazy { File(localModelDir, "${modelSpec.fileName}.gpu-starting") }
    private val gpuCrashedMark: File by lazy { File(localModelDir, "${modelSpec.fileName}.gpu-crashed") }
    private val localDownloadMutex = Mutex()
    private val localRuntimeLock = Mutex()
    private val localInferenceMutex = Mutex()
    private var localRuntime: LocalLlmRuntime? = null
    @Volatile private var modelIncompatible: Boolean = false
    @Volatile private var localModelIncompatibilityMessage: String? = null
    @Volatile private var cachedOpenClAvailable: Boolean? = null
    @Volatile private var warnedGpuFallback: Boolean = false
    @Volatile private var pendingWarningMessage: String? = null
    private val warningLock = Any()

    /** True when the model file is present, the right size and its SHA-256 matches. */
    suspend fun isLocalModelAvailable(): Boolean = isModelVerified()

    suspend fun isLocalModelUsable(): Boolean {
        if (modelIncompatible) {
            Log.w(TAG, "Local model flagged as incompatible; treating as unusable.")
            return false
        }
        return isModelVerified()
    }

    /** Free space the download needs: the file plus 20%. */
    fun getLocalModelRequiredBytes(): Long = modelSpec.expectedBytes * 12 / 10

    fun getLocalModelExpectedBytes(): Long = modelSpec.expectedBytes

    /** The model's SHA-256 once the file has been checked, else "". */
    fun getLocalModelSha256(): String = rememberedCheck()?.takeIf { it.valid }?.sha256.orEmpty()

    fun getLocalModelFilePath(): String = modelFile.absolutePath

    fun getLocalModelLabel(): String = modelSpec.label

    fun isLocalModelIncompatible(): Boolean = modelIncompatible

    fun getLocalModelIncompatibilityMessage(): String? = localModelIncompatibilityMessage

    fun consumeWarningMessage(): String? {
        synchronized(warningLock) {
            val message = pendingWarningMessage
            pendingWarningMessage = null
            return message
        }
    }

    fun hasEnoughStorage(minBytes: Long): Boolean {
        return try {
            val available = storageManager.getAllocatableBytes(StorageManager.UUID_DEFAULT)
            available >= minBytes
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check storage for the AI model.", e)
            false
        }
    }

    fun isOnWifi(): Boolean {
        return try {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            val onWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            Log.d(TAG, "Wifi connectivity available: $onWifi")
            onWifi
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check wifi connectivity.", e)
            false
        }
    }

    /**
     * Downloads the pinned model, resuming a partial `.part` file with a Range request when the server allows it.
     * The finished file must match the pinned size and SHA-256 before it replaces anything; then the files of the
     * models it replaces and the runtime's old caches are deleted.
     */
    suspend fun downloadLocalModel(onProgress: (Int) -> Unit): Boolean {
        return withContext(Dispatchers.IO) {
            localDownloadMutex.withLock {
                if (isModelVerified()) {
                    Log.i(TAG, "${modelSpec.label} already downloaded.")
                    onProgress(100)
                    return@withLock true
                }
                modelIncompatible = false
                localModelIncompatibilityMessage = null
                if (!localModelDir.exists() && !localModelDir.mkdirs()) {
                    Log.e(TAG, "Failed to create local model directory at ${localModelDir.absolutePath}.")
                    return@withLock false
                }
                try {
                    downloadToPart(onProgress) && finishDownload(onProgress)
                } catch (e: Exception) {
                    Log.e(TAG, "AI model download failed.", e)
                    false
                }
            }
        }
    }

    private fun downloadToPart(onProgress: (Int) -> Unit): Boolean {
        val expectedBytes = modelSpec.expectedBytes
        var existing = if (partFile.exists()) partFile.length() else 0L
        if (existing >= expectedBytes) {
            partFile.delete()
            existing = 0L
        }
        val requestBuilder = Request.Builder().url(modelSpec.url)
        if (existing > 0) requestBuilder.header("Range", "bytes=$existing-")
        Log.i(TAG, "Downloading ${modelSpec.label} from ${modelSpec.url} (resume at $existing).")
        downloadClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                Log.e(TAG, "AI model download failed: HTTP ${response.code}.")
                return false
            }
            val append = existing > 0 && response.code == HTTP_PARTIAL_CONTENT
            if (!append) existing = 0L
            val body = response.body ?: run {
                Log.e(TAG, "AI model download failed: empty body.")
                return false
            }
            body.byteStream().use { input ->
                FileOutputStream(partFile, append).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = existing
                    var lastPercent = -1
                    onProgress(percentOf(total))
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        total += read
                        val percent = percentOf(total)
                        if (percent != lastPercent) {
                            onProgress(percent)
                            lastPercent = percent
                        }
                    }
                    output.flush()
                }
            }
        }
        return true
    }

    private fun finishDownload(onProgress: (Int) -> Unit): Boolean {
        val size = partFile.length()
        if (size != modelSpec.expectedBytes) {
            Log.e(TAG, "AI model size mismatch after download. Expected ${modelSpec.expectedBytes}, got $size.")
            if (size > modelSpec.expectedBytes) partFile.delete()
            return false
        }
        val hash = computeSha256(partFile)
        if (hash == null || !hash.equals(modelSpec.expectedSha256, ignoreCase = true)) {
            Log.e(TAG, "AI model hash mismatch after download. Expected ${modelSpec.expectedSha256}, got $hash.")
            partFile.delete()
            return false
        }
        closeRuntime()
        if (modelFile.exists() && !modelFile.delete()) {
            Log.w(TAG, "Failed to delete the existing model before rename.")
        }
        if (!partFile.renameTo(modelFile)) {
            Log.e(TAG, "Failed to move the AI model into place.")
            partFile.delete()
            return false
        }
        rememberCheck(modelFile.length(), modelFile.lastModified(), hash, valid = true)
        deleteReplacedFiles()
        runtimeCacheDir.deleteRecursively()
        Log.i(TAG, "${modelSpec.label} download complete: ${modelFile.absolutePath}.")
        onProgress(100)
        return true
    }

    private fun percentOf(bytes: Long): Int =
        ((bytes * 100) / modelSpec.expectedBytes).toInt().coerceIn(0, 100)

    fun deleteLocalModel(): Boolean {
        return try {
            closeRuntime()
            modelIncompatible = false
            localModelIncompatibilityMessage = null
            partFile.delete()
            val deleted = if (modelFile.exists()) modelFile.delete() else true
            deleteReplacedFiles()
            runtimeCacheDir.deleteRecursively()
            gpuStartingMark.delete()
            gpuCrashedMark.delete()
            checkPrefs.edit().clear().apply()
            deleted
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete the AI model.", e)
            false
        }
    }

    suspend fun translateWithLocalModel(input: String): String? {
        if (isLocalModelIncompatible()) {
            Log.w(TAG, "Local model incompatible; skipping local translation.")
            return null
        }
        val prompt = buildTranslationPrompt(input)
        val response = generateLocalResponse(
            prompt = prompt,
            temperature = 0.2f,
            topK = 40,
            topP = DEFAULT_TOP_P
        )
        val parsed = response?.let { parseTranslationJson(it) }
        if (parsed != null) return parsed
        if (response.isNullOrBlank()) return null
        Log.w(TAG, "Translation response did not match JSON schema; retrying once.")
        val retryPrompt = buildTranslationRetryPrompt(input)
        val retryResponse = generateLocalResponse(
            prompt = retryPrompt,
            temperature = 0.2f,
            topK = 40,
            topP = DEFAULT_TOP_P
        )
        val retryParsed = retryResponse?.let { parseTranslationJson(it) }
        return retryParsed ?: retryResponse?.let { stripTurnTags(it).trim() }
    }

    /**
     * One answer from the on-device model. [maxOutputTokens] (default [DEFAULT_OUTPUT_TOKENS]) includes thinking
     * tokens when [enableThinking] is on; the prompt is cut to fit what is left of [LocalModelSpec.maxTokens].
     */
    suspend fun generateLocalResponse(
        prompt: String,
        temperature: Float,
        topK: Int,
        topP: Float = DEFAULT_TOP_P,
        enableThinking: Boolean = false,
        maxOutputTokens: Int? = null
    ): String? {
        if (isLocalModelIncompatible()) {
            Log.w(TAG, "Local model incompatible; skipping local generation.")
            return null
        }
        val outputBudget = maxOutputTokens ?: DEFAULT_OUTPUT_TOKENS
        val maxInputChars = maxInputChars(outputBudget)
        Log.d(
            TAG,
            "Local generation requested (promptChars=${prompt.length}, temp=$temperature, topK=$topK, " +
                "topP=$topP, thinking=$enableThinking, outputTokens=$outputBudget, maxInputChars=$maxInputChars)."
        )
        val truncatedPrompt = if (prompt.length > maxInputChars) {
            Log.w(TAG, "Input too long (${prompt.length} chars), truncating to $maxInputChars chars.")
            prompt.take(maxInputChars - TRUNCATION_MARKER.length) + TRUNCATION_MARKER
        } else {
            prompt
        }
        return executionGate.withPermit(scope = "llm_inference") {
            withContext(Dispatchers.Default) {
                val runtime = getOrCreateLocalRuntime() ?: return@withContext null
                val sampling = LlmSamplingConfig(
                    topK = topK.coerceIn(1, MAX_TOP_K),
                    topP = topP.coerceIn(0.0f, 1.0f).toDouble(),
                    temperature = temperature.toDouble(),
                    enableThinking = enableThinking,
                    maxOutputTokens = outputBudget
                )
                localInferenceMutex.withLock {
                    try {
                        val response = runtime.generate(truncatedPrompt, sampling)
                        if (response.isBlank()) {
                            Log.w(TAG, "Local model returned an empty response.")
                        } else {
                            Log.d(TAG, "Local model response chars=${response.length}.")
                        }
                        response.trim()
                    } catch (e: Exception) {
                        Log.e(TAG, "Local model generation failed.", e)
                        if (isCompatibilityError(e)) markModelIncompatible(e)
                        null
                    }
                }
            }
        }
    }

    /** Characters of prompt that fit beside [outputTokens], at about 1.8 characters a token for price data. */
    internal fun maxInputChars(outputTokens: Int): Int {
        val inputTokens = (modelSpec.maxTokens - outputTokens - TOKEN_MARGIN).coerceAtLeast(MIN_INPUT_TOKENS)
        return (inputTokens * CHARS_PER_TOKEN).toInt()
    }

    private suspend fun isModelVerified(): Boolean {
        if (!modelFile.exists()) {
            Log.d(TAG, "${modelSpec.label} missing at ${modelFile.absolutePath}.")
            return false
        }
        val size = modelFile.length()
        if (size != modelSpec.expectedBytes) {
            Log.w(TAG, "${modelSpec.label} size mismatch. Expected ${modelSpec.expectedBytes}, got $size.")
            return false
        }
        val lastModified = modelFile.lastModified()
        rememberedCheck()?.let { check ->
            if (check.size == size && check.lastModified == lastModified &&
                check.sha256.equals(modelSpec.expectedSha256, ignoreCase = true)
            ) {
                return check.valid
            }
        }
        return withContext(Dispatchers.IO) {
            val hash = computeSha256(modelFile)
            val matches = hash != null && hash.equals(modelSpec.expectedSha256, ignoreCase = true)
            if (!matches) Log.w(TAG, "${modelSpec.label} hash mismatch. Expected ${modelSpec.expectedSha256}, got $hash.")
            rememberCheck(size, lastModified, hash.orEmpty(), matches)
            matches
        }
    }

    private data class ModelCheck(val size: Long, val lastModified: Long, val sha256: String, val valid: Boolean)

    private fun rememberedCheck(): ModelCheck? {
        val sha = checkPrefs.getString(KEY_SHA, null) ?: return null
        return ModelCheck(
            size = checkPrefs.getLong(KEY_SIZE, -1L),
            lastModified = checkPrefs.getLong(KEY_MODIFIED, -1L),
            sha256 = sha,
            valid = checkPrefs.getBoolean(KEY_VALID, false)
        )
    }

    private fun rememberCheck(size: Long, lastModified: Long, sha256: String, valid: Boolean) {
        checkPrefs.edit()
            .putLong(KEY_SIZE, size)
            .putLong(KEY_MODIFIED, lastModified)
            .putString(KEY_SHA, sha256)
            .putBoolean(KEY_VALID, valid)
            .apply()
    }

    private fun deleteReplacedFiles() {
        modelSpec.replacedFileNames.forEach { name ->
            File(localModelDir, name).delete()
            File(localModelDir, "$name.part").delete()
        }
    }

    private fun computeSha256(file: File): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compute SHA-256 for the AI model.", e)
            null
        }
    }

    private suspend fun getOrCreateLocalRuntime(): LocalLlmRuntime? {
        if (modelIncompatible) return null
        return localRuntimeLock.withLock {
            localRuntime?.let { return@withLock it }
            if (!isModelVerified()) {
                Log.w(TAG, "${modelSpec.label} is not available for the runtime.")
                return@withLock null
            }
            runtimeCacheDir.mkdirs()
            val config = LocalLlmRuntimeConfig(
                modelPath = modelFile.absolutePath,
                backend = resolvePreferredBackend(),
                maxTokens = modelSpec.maxTokens,
                cacheDir = runtimeCacheDir.absolutePath
            )
            createRuntime(config)?.also { localRuntime = it }
        }
    }

    private fun createRuntime(config: LocalLlmRuntimeConfig): LocalLlmRuntime? {
        if (config.backend == LlmBackend.CPU) {
            return try {
                runtimeFactory.create(config)
            } catch (cpuError: Exception) {
                Log.e(TAG, "Failed to initialize the LiteRT-LM runtime on the CPU.", cpuError)
                markModelIncompatible(cpuError)
                null
            }
        }
        return try {
            gpuStartingMark.writeBytes(ByteArray(0))
            try {
                runtimeFactory.create(config)
            } finally {
                gpuStartingMark.delete()
            }
        } catch (gpuError: Exception) {
            Log.e(TAG, "GPU runtime init failed; falling back to the CPU.", gpuError)
            notifyGpuFallbackOnce()
            createRuntime(config.copy(backend = LlmBackend.CPU))
        }
    }

    private fun resolvePreferredBackend(): LlmBackend {
        if (gpuStartingMark.exists()) {
            // The last GPU start never returned: the process died in native code. Don't try the GPU again.
            gpuStartingMark.renameTo(gpuCrashedMark)
        }
        val override = gpuSupportedOverride
        val reason = when {
            gpuCrashedMark.exists() -> "an earlier GPU start crashed"
            override != null -> if (override()) null else "GPU not offered"
            isProbablyEmulator() -> "emulator detected"
            !isOpenClAvailable() -> "OpenCL not available"
            else -> null
        }
        if (reason != null) {
            Log.w(TAG, "Using the CPU for the AI model: $reason.")
            notifyGpuFallbackOnce()
            return LlmBackend.CPU
        }
        return LlmBackend.GPU
    }

    private fun isProbablyEmulator(): Boolean {
        val fingerprint = Build.FINGERPRINT
        val model = Build.MODEL
        val brand = Build.BRAND
        val device = Build.DEVICE
        val product = Build.PRODUCT
        val manufacturer = Build.MANUFACTURER
        val hardware = Build.HARDWARE
        val abis = Build.SUPPORTED_ABIS
        return fingerprint.startsWith("generic") ||
            fingerprint.startsWith("unknown") ||
            model.contains("google_sdk", ignoreCase = true) ||
            model.contains("emulator", ignoreCase = true) ||
            model.contains("android sdk built for x86", ignoreCase = true) ||
            manufacturer.contains("genymotion", ignoreCase = true) ||
            (brand.startsWith("generic") && device.startsWith("generic")) ||
            product.contains("sdk_gphone", ignoreCase = true) ||
            product.contains("emulator", ignoreCase = true) ||
            hardware.contains("ranchu", ignoreCase = true) ||
            hardware.contains("goldfish", ignoreCase = true) ||
            abis.any { it.startsWith("x86") }
    }

    private fun isOpenClAvailable(): Boolean {
        cachedOpenClAvailable?.let { return it }
        val candidates = listOf(
            "/system/lib64/libOpenCL.so",
            "/system/lib/libOpenCL.so",
            "/vendor/lib64/libOpenCL.so",
            "/vendor/lib/libOpenCL.so"
        )
        val loaded = candidates.any { path -> File(path).exists() } &&
            runCatching {
                System.loadLibrary("OpenCL")
                true
            }.getOrElse { false }
        cachedOpenClAvailable = loaded
        return loaded
    }

    private fun isCompatibilityError(e: Exception): Boolean {
        val message = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return message.contains("LiteRT", ignoreCase = true) ||
            message.contains("litertlm", ignoreCase = true) ||
            message.contains("model", ignoreCase = true) ||
            message.contains("signature", ignoreCase = true)
    }

    private fun markModelIncompatible(e: Exception) {
        if (modelIncompatible) return
        modelIncompatible = true
        localModelIncompatibilityMessage = "The ${modelSpec.label} AI model is not usable on this device."
        Log.e(TAG, "${modelSpec.label} marked incompatible. ${e.message}", e)
        closeRuntime()
    }

    private fun closeRuntime() {
        localRuntime?.close()
        localRuntime = null
    }

    private fun notifyGpuFallbackOnce() {
        if (warnedGpuFallback) return
        warnedGpuFallback = true
        synchronized(warningLock) {
            pendingWarningMessage = "GPU unavailable; the AI model runs on the CPU (slower)."
        }
    }

    private fun buildTranslationPrompt(input: String): String {
        return buildString {
            appendLine("<user_turn>")
            appendLine("Translate the Polish text to English.")
            appendLine("Reply ONLY with one-line JSON exactly like:")
            appendLine("{\"englishTranslation\":\"<english>\"}")
            appendLine("No extra words.")
            appendLine("End with </model_turn>.")
            appendLine("Polish: $input")
            appendLine("</user_turn>")
            append("<model_turn>")
        }
    }

    private fun buildTranslationRetryPrompt(input: String): String {
        return buildString {
            appendLine("<user_turn>")
            appendLine("Your previous response was invalid JSON.")
            appendLine("Reply ONLY with one-line JSON exactly like:")
            appendLine("{\"englishTranslation\":\"<english>\"}")
            appendLine("No extra words.")
            appendLine("End with </model_turn>.")
            appendLine("Polish: $input")
            appendLine("</user_turn>")
            append("<model_turn>")
        }
    }

    private fun parseTranslationJson(raw: String): String? {
        val normalized = normalizeTranslationJson(raw) ?: return null
        return try {
            val json = JSONObject(normalized)
            val translation = json.optString("englishTranslation").trim()
            translation.ifBlank { null }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse translation JSON: ${e.message}")
            null
        }
    }

    private fun normalizeTranslationJson(raw: String): String? {
        val stripped = stripTurnTags(raw)
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = stripped.indexOf('{')
        val end = stripped.lastIndexOf('}')
        if (start == -1 || end <= start) return null
        return stripped.substring(start, end + 1)
            .replace("“", "\"")
            .replace("”", "\"")
            .replace("’", "'")
    }

    private fun stripTurnTags(raw: String): String {
        return raw
            .replace("<user_turn>", "", ignoreCase = true)
            .replace("</user_turn>", "", ignoreCase = true)
            .replace("<model_turn>", "", ignoreCase = true)
            .replace("</model_turn>", "", ignoreCase = true)
    }

    companion object {
        private const val TAG = "NewsTranslationService"
        private const val LOCAL_MODEL_DIR_NAME = "llm"
        private const val RUNTIME_CACHE_DIR_NAME = "cache"
        private const val CHECK_PREFS = "local_model_check"
        private const val KEY_SIZE = "size"
        private const val KEY_MODIFIED = "last_modified"
        private const val KEY_SHA = "sha256"
        private const val KEY_VALID = "valid"
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val MAX_TOP_K = 40
        private const val DEFAULT_TOP_P = 0.95f
        private const val TRUNCATION_MARKER = "... [truncated]"

        /** Answer tokens when the caller doesn't say; thinking needs more (see AiSignalScorer). */
        const val DEFAULT_OUTPUT_TOKENS = 512
        private const val TOKEN_MARGIN = 64
        private const val MIN_INPUT_TOKENS = 256
        private const val CHARS_PER_TOKEN = 1.8
    }
}
