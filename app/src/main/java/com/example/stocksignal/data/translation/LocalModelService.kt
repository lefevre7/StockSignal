package com.example.stocksignal.data.translation

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.storage.StorageManager
import android.util.Log
import androidx.core.content.edit
import com.example.stocksignal.core.ExternalExecutionGate
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Downloads, checks and runs the on-device model for the AI score: one model of [LocalModelCatalog] at a time (Gemma 4
 * E2B, Bonsai 2 4B or Bonsai 2 2B since 2026-12-28; answers 50A–65A).
 *
 * - The download is pinned: size and SHA-256 must match, and an interrupted download resumes from its `.part` file.
 * - Only one model stays on the phone (59A): a newly downloaded model is checked first, then the other models' files go.
 * - A checked file is remembered (model, size, time, hash) so a big file isn't hashed again at every app start.
 * - The no-argument methods act on the model on the phone, or on the catalog's first model when none is.
 * - GPU or CPU (65A, no manual control): after a download the app times both once ([runSpeedTest]) and uses the faster
 *   one that works. A GPU start that never returned (a native crash takes the process down before any catch) leaves a
 *   mark beside the model, and the GPU is not tried again for it. The backend of the last start is remembered for
 *   Settings' "Runs on" line ([getBackendStatus]).
 * - Before a download the app checks free space (too little stops it) and Wi-Fi (mobile data asks first):
 *   [checkBeforeDownload]. Cancelling the caller (leaving the screen) stops the download; the `.part` file is kept
 *   and the next download resumes it.
 * - The runtime is closed (delete, a new download, the speed test) only while no answer is being generated: closing
 *   LiteRT-LM under a running answer could crash the app. Lock order: [localInferenceMutex], then [localRuntimeLock].
 */
@Singleton
class LocalModelService internal constructor(
    private val context: Context,
    private val runtimeFactory: LocalLlmRuntimeFactory,
    private val executionGate: ExternalExecutionGate,
    private val catalog: LocalModelCatalog,
    /** Tests decide whether the GPU is offered; the app checks for an emulator and OpenCL. */
    private val gpuSupportedOverride: (() -> Boolean)?,
    /** Tests give the phone's (total, available) memory in MB; the app asks Android. */
    private val memoryOverride: (() -> Pair<Int, Int>)? = null,
    /** The app process's resident memory in MB, sampled during the speed test; null when it can't be read. */
    private val residentMemoryMb: () -> Int? = ::readResidentMemoryMb
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        runtimeFactory: LocalLlmRuntimeFactory,
        executionGate: ExternalExecutionGate,
        catalog: LocalModelCatalog
    ) : this(context, runtimeFactory, executionGate, catalog, gpuSupportedOverride = null)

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
    private val runtimeCacheDir: File by lazy { File(localModelDir, RUNTIME_CACHE_DIR_NAME) }
    private val localDownloadMutex = Mutex()
    private val localRuntimeLock = Mutex()
    private val localInferenceMutex = Mutex()
    private var localRuntime: LocalLlmRuntime? = null
    @Volatile private var modelIncompatible: Boolean = false
    @Volatile private var localModelIncompatibilityMessage: String? = null
    @Volatile private var cachedOpenClAvailable: Boolean? = null
    @Volatile private var gpuStartInProgress: Boolean = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _speedTestState = MutableStateFlow<SpeedTestState>(SpeedTestState.Idle)

    /** The speed test that runs after a download (or from Settings): idle, running, or its result. */
    val speedTestState: StateFlow<SpeedTestState> = _speedTestState.asStateFlow()

    private fun modelFile(spec: LocalModelSpec) = File(localModelDir, spec.fileName)
    private fun partFile(spec: LocalModelSpec) = File(localModelDir, "${spec.fileName}.part")
    private fun gpuStartingMark(spec: LocalModelSpec) = File(localModelDir, "${spec.fileName}.gpu-starting")
    private fun gpuCrashedMark(spec: LocalModelSpec) = File(localModelDir, "${spec.fileName}.gpu-crashed")

    /** Every model the app offers. */
    fun getModels(): List<LocalModelSpec> = catalog.models

    /**
     * The model on the phone (its file is there; [isLocalModelAvailable] checks it), or null: the one a download made
     * the model on the phone, else (an install from before 2026-12-28, or a file put there by hand) the first in the
     * catalog whose file is there.
     */
    fun getActiveModel(): LocalModelSpec? {
        catalog.byId(checkPrefs.getString(KEY_ACTIVE_MODEL, null))?.takeIf { modelFile(it).exists() }?.let { return it }
        return catalog.models.firstOrNull { modelFile(it).exists() }
    }

    /** What the no-argument methods act on: the model on the phone, else the catalog's first model. */
    private fun currentSpec(): LocalModelSpec = getActiveModel() ?: catalog.models.first()

    /** True when the model file is present, the right size and its SHA-256 matches. */
    suspend fun isLocalModelAvailable(): Boolean = isModelVerified(currentSpec())

    suspend fun isLocalModelUsable(): Boolean {
        if (modelIncompatible) {
            Log.w(TAG, "Local model flagged as incompatible; treating as unusable.")
            return false
        }
        return isModelVerified(currentSpec())
    }

    /** Free space the download still needs: what is left of the file after any partial download, plus 20% of it. */
    fun getLocalModelRequiredBytes(spec: LocalModelSpec = currentSpec()): Long {
        val part = partFile(spec)
        val partBytes = if (part.exists()) part.length().coerceAtMost(spec.expectedBytes) else 0L
        return spec.expectedBytes - partBytes + spec.expectedBytes / 5
    }

    /** What to do before downloading (answer 98): free space must be there; off Wi-Fi the user is asked first. */
    suspend fun checkBeforeDownload(spec: LocalModelSpec = currentSpec()): DownloadCheck = withContext(Dispatchers.IO) {
        downloadCheck(
            alreadyDownloaded = getActiveModel()?.id == spec.id && isModelVerified(spec),
            enoughSpace = hasEnoughStorage(getLocalModelRequiredBytes(spec)),
            onWifi = isOnWifi()
        )
    }

    /**
     * Where the model runs (answer 99): the backend of its last start, remembered until the model is deleted, or else
     * the one its next start will try ([BackendStatus.confirmed] false). [BackendStatus.cpuFasterThanGpu] is set when
     * this phone's speed test found the CPU faster.
     */
    fun getBackendStatus(): BackendStatus {
        val spec = currentSpec()
        val cpuFaster = speedTestChoice(spec) == LlmBackend.CPU && savedSpeed(spec, LlmBackend.GPU) != null
        val remembered = checkPrefs.getString(KEY_BACKEND, null)
            ?.let { name -> LlmBackend.values().firstOrNull { it.name == name } }
        if (remembered != null) {
            return BackendStatus(remembered, confirmed = true, cpuFasterThanGpu = cpuFaster && remembered == LlmBackend.CPU)
        }
        // A GPU start mark left by an earlier process means that start crashed; the next start will use the CPU.
        val crashedBefore = gpuStartingMark(spec).exists() && !gpuStartInProgress
        val expected = if (crashedBefore || gpuBlockReason(spec) != null || speedTestChoice(spec) == LlmBackend.CPU) {
            LlmBackend.CPU
        } else {
            LlmBackend.GPU
        }
        return BackendStatus(expected, confirmed = false, cpuFasterThanGpu = cpuFaster && expected == LlmBackend.CPU)
    }

    fun getLocalModelExpectedBytes(): Long = currentSpec().expectedBytes

    /** The model's SHA-256 once the file has been checked, else "". */
    fun getLocalModelSha256(): String =
        rememberedCheck(currentSpec())?.takeIf { it.valid }?.sha256.orEmpty()

    fun getLocalModelFilePath(): String = modelFile(currentSpec()).absolutePath

    fun getLocalModelLabel(): String = currentSpec().label

    fun isLocalModelIncompatible(): Boolean = modelIncompatible

    fun getLocalModelIncompatibilityMessage(): String? = localModelIncompatibilityMessage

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

    /** The phone's memory right now and whether its GPU can be used, for the recommendation (answer 54A). */
    fun readDeviceState(): DeviceState {
        val (total, available) = memoryOverride?.invoke() ?: try {
            val info = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
            (info.totalMem / BYTES_PER_MB).toInt() to (info.availMem / BYTES_PER_MB).toInt()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read the phone's memory.", e)
            0 to 0
        }
        return DeviceState(totalMemoryMb = total, availableMemoryMb = available, gpuBlockedReason = gpuBlockReason(currentSpec()))
    }

    /** The model and backend to recommend for this phone right now (answers 55A and 64). */
    fun recommendModel(): AiModelAdvisor.Recommendation = AiModelAdvisor.recommend(readDeviceState())

    /** Downloads the model on the phone or, with none, the catalog's first model. */
    suspend fun downloadLocalModel(onProgress: (Int) -> Unit): Boolean = downloadLocalModel(currentSpec(), onProgress)

    /**
     * Downloads [spec], resuming a partial `.part` file with a Range request when the server allows it. The finished file
     * must match the pinned size and SHA-256 before it replaces anything; then the other models' files, the files of the
     * models it replaces and the runtime's old caches are deleted (one model at a time, answer 59A).
     */
    suspend fun downloadLocalModel(spec: LocalModelSpec, onProgress: (Int) -> Unit): Boolean {
        return withContext(Dispatchers.IO) {
            localDownloadMutex.withLock {
                if (isModelVerified(spec)) {
                    Log.i(TAG, "${spec.label} already downloaded.")
                    if (getActiveModel()?.id != spec.id) {
                        closeRuntimeWhenIdle()
                        activate(spec, rememberedCheck(spec)?.sha256.orEmpty())
                    }
                    onProgress(100)
                    return@withLock true
                }
                if (!localModelDir.exists() && !localModelDir.mkdirs()) {
                    Log.e(TAG, "Failed to create local model directory at ${localModelDir.absolutePath}.")
                    return@withLock false
                }
                // Only one download at a time keeps the phone's storage free: other models' partial files go.
                catalog.models.filter { it.id != spec.id }.forEach { partFile(it).delete() }
                try {
                    downloadToPart(spec, onProgress) && finishDownload(spec, onProgress)
                } catch (e: CancellationException) {
                    Log.i(TAG, "AI model download stopped; the partial file is kept to resume.")
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "AI model download failed.", e)
                    false
                }
            }
        }
    }

    private suspend fun downloadToPart(spec: LocalModelSpec, onProgress: (Int) -> Unit): Boolean {
        val part = partFile(spec)
        var existing = if (part.exists()) part.length() else 0L
        if (existing >= spec.expectedBytes) {
            part.delete()
            existing = 0L
        }
        val requestBuilder = Request.Builder().url(spec.url)
        if (existing > 0) requestBuilder.header("Range", "bytes=$existing-")
        Log.i(TAG, "Downloading ${spec.label} from ${spec.url} (resume at $existing).")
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
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = existing
                    var lastPercent = -1
                    onProgress(percentOf(spec, total))
                    while (true) {
                        // Stop when the caller is cancelled; what was written stays in the .part file.
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        total += read
                        val percent = percentOf(spec, total)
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

    private suspend fun finishDownload(spec: LocalModelSpec, onProgress: (Int) -> Unit): Boolean {
        val part = partFile(spec)
        val size = part.length()
        if (size != spec.expectedBytes) {
            Log.e(TAG, "AI model size mismatch after download. Expected ${spec.expectedBytes}, got $size.")
            if (size > spec.expectedBytes) part.delete()
            return false
        }
        val hash = computeSha256(part)
        if (hash == null || !hash.equals(spec.expectedSha256, ignoreCase = true)) {
            Log.e(TAG, "AI model hash mismatch after download. Expected ${spec.expectedSha256}, got $hash.")
            part.delete()
            return false
        }
        closeRuntimeWhenIdle()
        val target = modelFile(spec)
        if (target.exists() && !target.delete()) {
            Log.w(TAG, "Failed to delete the existing model before rename.")
        }
        if (!part.renameTo(target)) {
            Log.e(TAG, "Failed to move the AI model into place.")
            part.delete()
            return false
        }
        activate(spec, hash)
        Log.i(TAG, "${spec.label} download complete: ${target.absolutePath}.")
        onProgress(100)
        return true
    }

    /**
     * Makes the checked [spec] the model on the phone: the other models' files, the files of the models it replaces, the
     * runtime's caches and everything remembered about the old model go. Called with no runtime open.
     */
    private fun activate(spec: LocalModelSpec, sha256: String) {
        catalog.models.filter { it.id != spec.id }.forEach { other ->
            modelFile(other).delete()
            partFile(other).delete()
            gpuStartingMark(other).delete()
            gpuCrashedMark(other).delete()
        }
        deleteReplacedFiles()
        runtimeCacheDir.deleteRecursively()
        modelIncompatible = false
        localModelIncompatibilityMessage = null
        val file = modelFile(spec)
        checkPrefs.edit { clear() }
        rememberCheck(spec, file.length(), file.lastModified(), sha256, valid = true)
        checkPrefs.edit { putString(KEY_ACTIVE_MODEL, spec.id) }
        _speedTestState.value = SpeedTestState.Idle
    }

    private fun percentOf(spec: LocalModelSpec, bytes: Long): Int =
        ((bytes * 100) / spec.expectedBytes).toInt().coerceIn(0, 100)

    /** Deletes the model and everything remembered about it, after any answer being generated has finished. */
    suspend fun deleteLocalModel(): Boolean {
        return try {
            closeRuntimeWhenIdle()
            modelIncompatible = false
            localModelIncompatibilityMessage = null
            var deleted = true
            catalog.models.forEach { spec ->
                partFile(spec).delete()
                val file = modelFile(spec)
                if (file.exists() && !file.delete()) deleted = false
                gpuStartingMark(spec).delete()
                gpuCrashedMark(spec).delete()
            }
            deleteReplacedFiles()
            runtimeCacheDir.deleteRecursively()
            checkPrefs.edit { clear() }
            _speedTestState.value = SpeedTestState.Idle
            deleted
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete the AI model.", e)
            false
        }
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
                val sampling = LlmSamplingConfig(
                    topK = topK.coerceIn(1, MAX_TOP_K),
                    topP = topP.coerceIn(0.0f, 1.0f).toDouble(),
                    temperature = temperature.toDouble(),
                    enableThinking = enableThinking,
                    maxOutputTokens = outputBudget
                )
                // The runtime is taken while holding the inference lock, so a delete or a new download can't close it
                // between here and the end of the answer.
                localInferenceMutex.withLock {
                    val runtime = getOrCreateLocalRuntime() ?: return@withLock null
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
        val inputTokens = (currentSpec().maxTokens - outputTokens - TOKEN_MARGIN).coerceAtLeast(MIN_INPUT_TOKENS)
        return (inputTokens * CHARS_PER_TOKEN).toInt()
    }

    /** Starts [runSpeedTest] in the background; [speedTestState] follows it. Does nothing while one is running. */
    fun startSpeedTest() {
        if (_speedTestState.value is SpeedTestState.Running) return
        _speedTestState.value = SpeedTestState.Running
        serviceScope.launch {
            val result = try {
                runSpeedTest()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Speed test failed.", e)
                null
            }
            _speedTestState.value = result?.let { SpeedTestState.Done(it) } ?: SpeedTestState.Idle
        }
    }

    /**
     * The speed test (answers 54A, second step, and 65A): LiteRT-LM's benchmark reads [SPEED_TEST_PREFILL_TOKENS] and
     * writes [SPEED_TEST_DECODE_TOKENS] on the GPU (when it can be used), then on the CPU, while the app's resident
     * memory is sampled. The CPU is skipped when the GPU worked and the model's CPU run wouldn't fit in the memory free
     * right now ([DeviceState.memoryBudgetMb]). The faster backend that worked is used from then on. Waits for any
     * answer being generated; null when no checked model is on the phone.
     */
    suspend fun runSpeedTest(): SpeedTestResult? = withContext(Dispatchers.IO) {
        val spec = getActiveModel() ?: return@withContext null
        if (!isModelVerified(spec)) return@withContext null
        executionGate.withPermit(scope = "llm_speed_test") {
            localInferenceMutex.withLock {
                localRuntimeLock.withLock { closeRuntimeLocked() }
                runtimeCacheDir.mkdirs()
                val device = readDeviceState()
                var gpu: BackendSpeed? = null
                var gpuNote: String? = gpuBlockReason(spec)
                if (gpuNote == null) {
                    gpuStartInProgress = true
                    gpuStartingMark(spec).writeBytes(ByteArray(0))
                    try {
                        gpu = measureSpeed(spec, LlmBackend.GPU)
                    } catch (e: Exception) {
                        Log.e(TAG, "Speed test: the GPU didn't start.", e)
                        gpuNote = "it didn't start"
                    } finally {
                        gpuStartingMark(spec).delete()
                        gpuStartInProgress = false
                    }
                }
                var cpu: BackendSpeed? = null
                var cpuNote: String? = null
                val cpuPeak = spec.referenceFor(LlmBackend.CPU)?.peakMemoryMb
                if (gpu != null && cpuPeak != null && cpuPeak > device.memoryBudgetMb) {
                    cpuNote = "it needs about ${gigabytes(cpuPeak)} GB, more than is free right now"
                } else {
                    try {
                        cpu = measureSpeed(spec, LlmBackend.CPU)
                    } catch (e: Exception) {
                        Log.e(TAG, "Speed test: the CPU didn't start.", e)
                        cpuNote = "it didn't start"
                        if (gpu == null && isCompatibilityError(e)) markModelIncompatible(e)
                    }
                }
                val chosen = listOfNotNull(gpu?.let { LlmBackend.GPU to it }, cpu?.let { LlmBackend.CPU to it })
                    .minByOrNull { (_, speed) -> speed.secondsPerStock() }?.first
                val result = SpeedTestResult(spec.id, gpu, cpu, chosen, gpuNote, cpuNote)
                saveSpeedTest(result)
                result
            }
        }
    }

    /** The last speed test of the model on the phone, or null when it hasn't been tested. */
    fun getSpeedTestResult(): SpeedTestResult? {
        val spec = getActiveModel() ?: return null
        if (checkPrefs.getString(KEY_SPEED_MODEL, null) != spec.id) return null
        return SpeedTestResult(
            modelId = spec.id,
            gpu = savedSpeed(spec, LlmBackend.GPU),
            cpu = savedSpeed(spec, LlmBackend.CPU),
            chosen = speedTestChoice(spec),
            gpuNote = checkPrefs.getString(KEY_SPEED_GPU_NOTE, null),
            cpuNote = checkPrefs.getString(KEY_SPEED_CPU_NOTE, null)
        )
    }

    private fun measureSpeed(spec: LocalModelSpec, backend: LlmBackend): BackendSpeed {
        val config = LocalLlmRuntimeConfig(
            modelPath = modelFile(spec).absolutePath,
            backend = backend,
            maxTokens = spec.maxTokens,
            cacheDir = runtimeCacheDir.absolutePath,
            enableYnnpack = spec.enableYnnpack
        )
        val peak = AtomicInteger(-1)
        fun sample() = residentMemoryMb()?.let { now -> peak.accumulateAndGet(now, ::maxOf) }
        val sampler = Thread {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    sample()
                    Thread.sleep(MEMORY_SAMPLE_MS)
                }
            } catch (_: InterruptedException) {
                // The benchmark finished.
            }
        }.apply { isDaemon = true; start() }
        val run = try {
            runtimeFactory.benchmark(config, SPEED_TEST_PREFILL_TOKENS, SPEED_TEST_DECODE_TOKENS)
        } finally {
            sampler.interrupt()
            sampler.join(MEMORY_SAMPLE_MS * 4)
        }
        sample()
        return BackendSpeed(run.prefillTokensPerSecond, run.decodeTokensPerSecond, peak.get().takeIf { it >= 0 })
    }

    private fun saveSpeedTest(result: SpeedTestResult) {
        checkPrefs.edit {
            putString(KEY_SPEED_MODEL, result.modelId)
            putString(KEY_SPEED_GPU, result.gpu?.encode())
            putString(KEY_SPEED_CPU, result.cpu?.encode())
            putString(KEY_SPEED_CHOICE, result.chosen?.name)
            putString(KEY_SPEED_GPU_NOTE, result.gpuNote)
            putString(KEY_SPEED_CPU_NOTE, result.cpuNote)
            // The next start uses the speed test's choice, so the last start's backend is forgotten.
            remove(KEY_BACKEND)
        }
    }

    private fun savedSpeed(spec: LocalModelSpec, backend: LlmBackend): BackendSpeed? {
        if (checkPrefs.getString(KEY_SPEED_MODEL, null) != spec.id) return null
        val key = if (backend == LlmBackend.GPU) KEY_SPEED_GPU else KEY_SPEED_CPU
        return checkPrefs.getString(key, null)?.let { BackendSpeed.decode(it) }
    }

    private fun speedTestChoice(spec: LocalModelSpec): LlmBackend? {
        if (checkPrefs.getString(KEY_SPEED_MODEL, null) != spec.id) return null
        return checkPrefs.getString(KEY_SPEED_CHOICE, null)?.let { name -> LlmBackend.values().firstOrNull { it.name == name } }
    }

    private suspend fun isModelVerified(spec: LocalModelSpec): Boolean {
        val file = modelFile(spec)
        if (!file.exists()) {
            Log.d(TAG, "${spec.label} missing at ${file.absolutePath}.")
            return false
        }
        val size = file.length()
        if (size != spec.expectedBytes) {
            Log.w(TAG, "${spec.label} size mismatch. Expected ${spec.expectedBytes}, got $size.")
            return false
        }
        val lastModified = file.lastModified()
        rememberedCheck(spec)?.let { check ->
            // The hash of this exact file (same size and time) is known: no need to read it again, whether it matched
            // or not. An empty hash means the last read failed, so that one is tried again.
            if (check.size == size && check.lastModified == lastModified && check.sha256.isNotEmpty()) {
                return check.valid && check.sha256.equals(spec.expectedSha256, ignoreCase = true)
            }
        }
        return withContext(Dispatchers.IO) {
            val hash = computeSha256(file)
            val matches = hash != null && hash.equals(spec.expectedSha256, ignoreCase = true)
            if (!matches) Log.w(TAG, "${spec.label} hash mismatch. Expected ${spec.expectedSha256}, got $hash.")
            rememberCheck(spec, size, lastModified, hash.orEmpty(), matches)
            matches
        }
    }

    private data class ModelCheck(val size: Long, val lastModified: Long, val sha256: String, val valid: Boolean)

    /**
     * The remembered check of [spec]'s file. Checks saved before 2026-12-28 named no model; they belong to Gemma 4 E2B,
     * the only model then, so they count for the model whose pinned hash they hold.
     */
    private fun rememberedCheck(spec: LocalModelSpec): ModelCheck? {
        val sha = checkPrefs.getString(KEY_SHA, null) ?: return null
        val modelId = checkPrefs.getString(KEY_MODEL_ID, null)
        if (modelId != null && modelId != spec.id) return null
        if (modelId == null && !sha.equals(spec.expectedSha256, ignoreCase = true)) return null
        return ModelCheck(
            size = checkPrefs.getLong(KEY_SIZE, -1L),
            lastModified = checkPrefs.getLong(KEY_MODIFIED, -1L),
            sha256 = sha,
            valid = checkPrefs.getBoolean(KEY_VALID, false)
        )
    }

    private fun rememberCheck(spec: LocalModelSpec, size: Long, lastModified: Long, sha256: String, valid: Boolean) {
        checkPrefs.edit {
            putString(KEY_MODEL_ID, spec.id)
            putLong(KEY_SIZE, size)
            putLong(KEY_MODIFIED, lastModified)
            putString(KEY_SHA, sha256)
            putBoolean(KEY_VALID, valid)
        }
    }

    private fun deleteReplacedFiles() {
        catalog.models.flatMap { it.replacedFileNames }.forEach { name ->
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
            val spec = currentSpec()
            if (!isModelVerified(spec)) {
                Log.w(TAG, "${spec.label} is not available for the runtime.")
                return@withLock null
            }
            runtimeCacheDir.mkdirs()
            val config = LocalLlmRuntimeConfig(
                modelPath = modelFile(spec).absolutePath,
                backend = resolvePreferredBackend(spec),
                maxTokens = spec.maxTokens,
                cacheDir = runtimeCacheDir.absolutePath,
                enableYnnpack = spec.enableYnnpack
            )
            createRuntime(spec, config)?.also { localRuntime = it }
        }
    }

    private fun createRuntime(spec: LocalModelSpec, config: LocalLlmRuntimeConfig): LocalLlmRuntime? {
        if (config.backend == LlmBackend.CPU) {
            return try {
                runtimeFactory.create(config).also { rememberBackend(LlmBackend.CPU) }
            } catch (cpuError: Exception) {
                Log.e(TAG, "Failed to initialize the LiteRT-LM runtime on the CPU.", cpuError)
                markModelIncompatible(cpuError)
                null
            }
        }
        return try {
            gpuStartInProgress = true
            gpuStartingMark(spec).writeBytes(ByteArray(0))
            try {
                runtimeFactory.create(config).also { rememberBackend(LlmBackend.GPU) }
            } finally {
                gpuStartingMark(spec).delete()
                gpuStartInProgress = false
            }
        } catch (gpuError: Exception) {
            Log.e(TAG, "GPU runtime init failed; falling back to the CPU.", gpuError)
            createRuntime(spec, config.copy(backend = LlmBackend.CPU))
        }
    }

    private fun resolvePreferredBackend(spec: LocalModelSpec): LlmBackend {
        if (gpuStartingMark(spec).exists()) {
            // The last GPU start never returned: the process died in native code. Don't try the GPU again.
            gpuStartingMark(spec).renameTo(gpuCrashedMark(spec))
        }
        val reason = gpuBlockReason(spec)
        if (reason != null) {
            Log.w(TAG, "Using the CPU for the AI model: $reason.")
            return LlmBackend.CPU
        }
        if (speedTestChoice(spec) == LlmBackend.CPU) {
            Log.i(TAG, "Using the CPU for the AI model: it was faster in this phone's speed test.")
            return LlmBackend.CPU
        }
        return LlmBackend.GPU
    }

    /** Why the GPU won't be tried, or null when it will be. */
    private fun gpuBlockReason(spec: LocalModelSpec): String? {
        val override = gpuSupportedOverride
        return when {
            gpuCrashedMark(spec).exists() -> "an earlier GPU start crashed"
            override != null -> if (override()) null else "GPU not offered"
            isProbablyEmulator() -> "emulator detected"
            !isOpenClAvailable() -> "OpenCL not available"
            else -> null
        }
    }

    private fun rememberBackend(backend: LlmBackend) {
        checkPrefs.edit { putString(KEY_BACKEND, backend.name) }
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
        val label = currentSpec().label
        modelIncompatible = true
        localModelIncompatibilityMessage = "The $label AI model is not usable on this device."
        Log.e(TAG, "$label marked incompatible. ${e.message}", e)
        // Called while holding the inference lock (a failed answer or the speed test) or the runtime lock (a failed
        // start), so no answer is using the runtime.
        closeRuntimeLocked()
    }

    /**
     * Frees the model's memory once no answer is being generated; the next answer loads it again. The app keeps one
     * service; the device tests make several in one process and call this so their models don't add up.
     */
    internal suspend fun releaseRuntime() = closeRuntimeWhenIdle()

    /** Closes the runtime once no answer is being generated, then forgets it. */
    private suspend fun closeRuntimeWhenIdle() {
        localInferenceMutex.withLock { localRuntimeLock.withLock { closeRuntimeLocked() } }
    }

    /** Only for callers that already hold [localInferenceMutex] or [localRuntimeLock]. */
    private fun closeRuntimeLocked() {
        localRuntime?.close()
        localRuntime = null
    }

    /** The result of [checkBeforeDownload]. */
    enum class DownloadCheck {
        /** Go ahead (also when the model is already downloaded: the download then returns at once). */
        READY,
        /** Too little free space: don't start. */
        NOT_ENOUGH_SPACE,
        /** Not on Wi-Fi: ask before using mobile data. */
        NOT_ON_WIFI
    }

    /**
     * [backend] the model runs on; [confirmed] when a start really used it, false for the backend the next start will
     * try; [cpuFasterThanGpu] when it is the CPU because this phone's speed test found it faster.
     */
    data class BackendStatus(val backend: LlmBackend, val confirmed: Boolean, val cpuFasterThanGpu: Boolean = false)

    /** One backend's speed in the speed test; [peakMemoryMb] is the app's resident memory at its highest, if read. */
    data class BackendSpeed(val prefillTokensPerSecond: Double, val decodeTokensPerSecond: Double, val peakMemoryMb: Int?) {
        fun secondsPerStock(): Double =
            BackendMeasurement(prefillTokensPerSecond, decodeTokensPerSecond, 0, "").secondsPerStock() ?: Double.MAX_VALUE

        /** Full precision (Kotlin writes doubles with a decimal point whatever the phone's language), so it reads back equal. */
        internal fun encode(): String = "$prefillTokensPerSecond,$decodeTokensPerSecond,${peakMemoryMb ?: -1}"

        companion object {
            internal fun decode(text: String): BackendSpeed? {
                val parts = text.split(',')
                if (parts.size != 3) return null
                val prefill = parts[0].toDoubleOrNull() ?: return null
                val decode = parts[1].toDoubleOrNull() ?: return null
                val peak = parts[2].toIntOrNull() ?: return null
                return BackendSpeed(prefill, decode, peak.takeIf { it >= 0 })
            }
        }
    }

    /** A speed test of the model [modelId]: each backend's speed, or why it wasn't measured, and the backend chosen. */
    data class SpeedTestResult(
        val modelId: String,
        val gpu: BackendSpeed?,
        val cpu: BackendSpeed?,
        val chosen: LlmBackend?,
        val gpuNote: String?,
        val cpuNote: String?
    )

    sealed interface SpeedTestState {
        data object Idle : SpeedTestState
        data object Running : SpeedTestState
        data class Done(val result: SpeedTestResult) : SpeedTestState
    }

    companion object {
        private const val TAG = "LocalModelService"
        private const val LOCAL_MODEL_DIR_NAME = "llm"
        private const val RUNTIME_CACHE_DIR_NAME = "cache"
        private const val CHECK_PREFS = "local_model_check"
        /** Which model the remembered check ([KEY_SIZE] … [KEY_VALID]) is for. */
        private const val KEY_MODEL_ID = "model_id"
        /** The model on the phone, set when a download (or a checked file) becomes it. */
        private const val KEY_ACTIVE_MODEL = "active_model"
        private const val KEY_SIZE = "size"
        private const val KEY_MODIFIED = "last_modified"
        private const val KEY_SHA = "sha256"
        private const val KEY_VALID = "valid"
        private const val KEY_BACKEND = "backend"
        private const val KEY_SPEED_MODEL = "speed_model"
        private const val KEY_SPEED_GPU = "speed_gpu"
        private const val KEY_SPEED_CPU = "speed_cpu"
        private const val KEY_SPEED_CHOICE = "speed_choice"
        private const val KEY_SPEED_GPU_NOTE = "speed_gpu_note"
        private const val KEY_SPEED_CPU_NOTE = "speed_cpu_note"
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val MAX_TOP_K = 40
        private const val DEFAULT_TOP_P = 0.95f
        private const val TRUNCATION_MARKER = "... [truncated]"
        private const val BYTES_PER_MB = 1024L * 1024L
        private const val MEMORY_SAMPLE_MS = 200L

        /** The speed test's prompt and answer lengths (Bonsai Bench used 256 / 64; a shorter answer keeps it quick). */
        const val SPEED_TEST_PREFILL_TOKENS = 256
        const val SPEED_TEST_DECODE_TOKENS = 32

        /** Answer tokens when the caller doesn't say; thinking needs more (see AiSignalScorer). */
        const val DEFAULT_OUTPUT_TOKENS = 512
        private const val TOKEN_MARGIN = 64
        private const val MIN_INPUT_TOKENS = 256
        private const val CHARS_PER_TOKEN = 1.8

        /** Free space comes first (it stops the download), then Wi-Fi (it only asks). */
        internal fun downloadCheck(alreadyDownloaded: Boolean, enoughSpace: Boolean, onWifi: Boolean): DownloadCheck = when {
            alreadyDownloaded -> DownloadCheck.READY
            !enoughSpace -> DownloadCheck.NOT_ENOUGH_SPACE
            !onWifi -> DownloadCheck.NOT_ON_WIFI
            else -> DownloadCheck.READY
        }

        /** MB shown as GB with one decimal (1,860 MB → "1.8"). */
        internal fun gigabytes(megabytes: Int): String = String.format(Locale.US, "%.1f", megabytes / 1024.0)
    }
}

/** The app process's resident memory (VmRSS) in MB from /proc/self/status, or null where that can't be read. */
internal fun readResidentMemoryMb(): Int? = try {
    File("/proc/self/status").useLines { lines ->
        lines.firstOrNull { it.startsWith("VmRSS:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
            ?.let { kb -> (kb / 1024).toInt() }
    }
} catch (_: Exception) {
    null
}
