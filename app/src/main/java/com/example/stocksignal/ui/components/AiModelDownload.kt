package com.example.stocksignal.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.example.stocksignal.data.translation.AiModelAdvisor
import com.example.stocksignal.data.translation.BackendMeasurement
import com.example.stocksignal.data.translation.LlmBackend
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelSpec
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Wording for the AI models: the download checks (answer 98), Settings' "Runs on" line (answer 99), each model's note
 * (57A), the recommendation (54A, 55A, 64) and the speed test (54A, 65A).
 */
object AiModelText {
    const val MOBILE_DATA_TITLE = "Not on Wi-Fi"
    const val DOWNLOAD_ANYWAY = "Download anyway"

    /** At the top of the model list (57A). */
    const val MODELS_INTRO =
        "An AI model on your phone writes the AI score. Bigger models are usually smarter but need more memory. " +
            "Gemma 4 E2B is the exception on a GPU: it needs less memory than Bonsai 2 4B and is faster and more accurate."

    /** "Bonsai 2 2B is a 519 MB download. On mobile data it can use a lot of your data plan." */
    fun mobileDataMessage(spec: LocalModelSpec): String =
        "${spec.label} is a ${downloadSize(spec.expectedBytes)} download. On mobile data it can use a lot of your data plan."

    /** For example "Not enough free space: the AI model needs 3.1 GB free." (decimal GB, as Android shows storage). */
    fun notEnoughSpace(requiredBytes: Long): String =
        "Not enough free space: the AI model needs %.1f GB free.".format(Locale.US, requiredBytes / 1_000_000_000.0)

    /**
     * "GPU", "CPU (slower)", "GPU (expected)", "CPU (expected, slower)", or "CPU (faster than the GPU on this phone)" when
     * the speed test chose it: expected until a start has used it.
     */
    fun runsOn(status: LocalModelService.BackendStatus): String {
        val notes = listOfNotNull(
            "expected".takeIf { !status.confirmed },
            when {
                status.backend == LlmBackend.CPU && status.cpuFasterThanGpu -> "faster than the GPU on this phone"
                status.backend == LlmBackend.CPU -> "slower"
                else -> null
            }
        )
        val name = status.backend.name
        return if (notes.isEmpty()) name else "$name (${notes.joinToString(", ")})"
    }

    /** Storage as Android shows it (decimal): "2.6 GB", "1.2 GB", "519 MB". */
    fun downloadSize(bytes: Long): String =
        if (bytes >= 1_000_000_000L) String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000.0)
        else "${(bytes / 1_000_000.0).roundToInt()} MB"

    /** Memory in GB with one decimal (1,860 MB → "1.8"). */
    fun memory(megabytes: Int): String = String.format(Locale.US, "%.1f", megabytes / 1024.0)

    /** "26 s", "1.6 min". */
    fun duration(seconds: Double): String =
        if (seconds < 90) "${seconds.roundToInt()} s" else String.format(Locale.US, "%.1f min", seconds / 60)

    /**
     * The note by a model (57A, shown as % correct, the owner's wording): "2.6 GB download · about 1.8 GB of memory while
     * running · about 14 s a stock · 93% correct on our tests". [measurement] is this phone's speed test when it has
     * one, otherwise the model's reference phone; the time is left out when the speed wasn't measured.
     */
    fun modelNote(spec: LocalModelSpec, measurement: BackendMeasurement?): String {
        val parts = mutableListOf("${downloadSize(spec.expectedBytes)} download")
        measurement?.let { m ->
            if (m.peakMemoryMb > 0) parts += "about ${memory(m.peakMemoryMb)} GB of memory while running"
            m.secondsPerStock()?.let { parts += "about ${duration(it)} a stock" }
        }
        parts += "${spec.testsCorrectPercent}% correct on our tests"
        return parts.joinToString(" · ")
    }

    /** Where the note's memory and speed come from: "Measured on a Galaxy S21 FE's GPU." */
    fun measurementSource(measurement: BackendMeasurement?, backend: LlmBackend): String = when {
        measurement == null -> "Not measured on a phone yet."
        measurement.secondsPerStock() == null ->
            "Memory measured on ${measurement.measuredOn}'s ${backend.name}; speed not measured on a phone."
        else -> "Measured on ${measurement.measuredOn}'s ${backend.name}."
    }

    /** Under Bonsai 2 2B (61A): "Thinking lowers this model's accuracy (83% → 71% correct on our tests)." */
    fun thinkingWarning(spec: LocalModelSpec): String? = spec.thinkingTestsCorrectPercent
        ?.takeIf { it < spec.testsCorrectPercent }
        ?.let { "Thinking lowers this model's accuracy (${spec.testsCorrectPercent}% → $it% correct on our tests)." }

    /** "Recommended for this phone right now: Gemma 4 E2B on the GPU" */
    fun recommendationTitle(rec: AiModelAdvisor.Recommendation): String =
        "Recommended for this phone right now: ${rec.spec.label} on the ${rec.backend.name}"

    /** Why (54A): the phone's memory and GPU, what is free right now, and why this model. */
    fun recommendationReason(rec: AiModelAdvisor.Recommendation): String {
        val d = rec.device
        val phone = buildString {
            append("This phone has ${memory(d.totalMemoryMb)} GB of memory")
            if (d.gpuUsable) append(" and a GPU the model can use") else append(", and its GPU can't be used (${d.gpuBlockedReason})")
            append(". About ${memory(d.memoryBudgetMb)} GB can hold a model right now: ${memory(d.availableMemoryMb)} GB free")
            append(" plus about ${memory(d.reclaimableMemoryMb)} GB Android frees by closing background apps.")
        }
        val backend = rec.backend.name
        val peak = rec.peakMemoryMb?.let { memory(it) } ?: "?"
        val accuracy = "${rec.spec.testsCorrectPercent}% correct on our tests"
        val model = when (rec.fit) {
            AiModelAdvisor.Fit.FITS -> when (rec.spec.id) {
                LocalModelSpec.GEMMA_4_E2B.id ->
                    "${rec.spec.label} needs about $peak GB on the $backend and is the most accurate model ($accuracy)" +
                        if (rec.backend == LlmBackend.GPU) " and the fastest." else "."
                LocalModelSpec.BONSAI_2_4B.id -> {
                    val gemma = LocalModelSpec.GEMMA_4_E2B.referenceFor(LlmBackend.CPU)?.peakMemoryMb?.let { memory(it) } ?: "?"
                    "Without a GPU, Gemma 4 E2B needs about $gemma GB, too much for a phone with less than 8 GB. " +
                        "${rec.spec.label} needs about $peak GB and is the next most accurate ($accuracy)."
                }
                else -> "With less than 6 GB, the smallest model is the safe choice: ${rec.spec.label} needs about $peak GB ($accuracy)."
            }
            AiModelAdvisor.Fit.STEPPED_DOWN -> {
                val tierPeak = rec.tierPeakMemoryMb?.let { memory(it) } ?: "?"
                "${rec.tierSpec.label} suits a phone like this, but it needs about $tierPeak GB, more than is free right now. " +
                    "${rec.spec.label} needs about $peak GB ($accuracy). Close some apps and open Settings again to see " +
                    "${rec.tierSpec.label} recommended."
            }
            AiModelAdvisor.Fit.TOO_LITTLE_FREE ->
                "Even ${rec.spec.label}, the smallest model, needs about $peak GB, more than is free right now. " +
                    "Close some apps before it runs."
        }
        return "$phone $model"
    }

    const val SPEED_TEST_RUNNING = "Testing speed on this phone…"
    const val SPEED_TEST_NOT_RUN = "Not speed-tested on this phone yet."

    /**
     * "Speed test on this phone: GPU 225 / 10.3 tokens a second, 1.1 GB of memory; CPU 22.8 / 6.7 tokens a second,
     * 1.2 GB of memory. Uses the GPU, about 26 s a stock." (reading the prompt / writing the answer)
     */
    fun speedTestSummary(result: LocalModelService.SpeedTestResult): String {
        fun speeds(s: LocalModelService.BackendSpeed): String = buildString {
            append(rate(s.prefillTokensPerSecond)).append(" / ").append(rate(s.decodeTokensPerSecond)).append(" tokens a second")
            s.peakMemoryMb?.let { append(", ${memory(it)} GB of memory") }
        }
        val gpu = result.gpu?.let { "GPU ${speeds(it)}" } ?: "GPU not used: ${result.gpuNote ?: "not tested"}"
        val cpu = result.cpu?.let { "CPU ${speeds(it)}" } ?: "CPU not tested: ${result.cpuNote ?: "not tested"}"
        val chosen = result.chosen?.let { backend ->
            val speed = if (backend == LlmBackend.GPU) result.gpu else result.cpu
            "Uses the ${backend.name}" + (speed?.let { ", about ${duration(it.secondsPerStock())} a stock" } ?: "") + "."
        } ?: "Neither started on this phone."
        return "Speed test on this phone: $gpu; $cpu. $chosen"
    }

    private fun rate(tokensPerSecond: Double): String =
        if (tokensPerSecond >= 100) tokensPerSecond.roundToInt().toString()
        else String.format(Locale.US, "%.1f", tokensPerSecond)
}

/** Asks before a model download uses mobile data. */
@Composable
fun MobileDataDownloadDialog(message: String, onDownloadAnyway: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(AiModelText.MOBILE_DATA_TITLE) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onDownloadAnyway, modifier = Modifier.testTag("ai_model_download_anyway")) {
                Text(AiModelText.DOWNLOAD_ANYWAY)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel")
            }
        }
    )
}
