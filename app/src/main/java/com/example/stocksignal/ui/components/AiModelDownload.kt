package com.example.stocksignal.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.example.stocksignal.data.translation.LlmBackend
import com.example.stocksignal.data.translation.LocalModelService
import java.util.Locale

/** Wording for the AI model download checks (answer 98) and Settings' "Runs on" line (answer 99). */
object AiModelText {
    const val MOBILE_DATA_TITLE = "Not on Wi-Fi"
    const val MOBILE_DATA_MESSAGE =
        "The AI model is a 2.6 GB download. On mobile data it can use a lot of your data plan."
    const val DOWNLOAD_ANYWAY = "Download anyway"

    /** For example "Not enough free space: the AI model needs 3.1 GB free." (decimal GB, as Android shows storage). */
    fun notEnoughSpace(requiredBytes: Long): String =
        "Not enough free space: the AI model needs %.1f GB free.".format(Locale.US, requiredBytes / 1_000_000_000.0)

    /** "GPU", "CPU (slower)", "GPU (expected)" or "CPU (expected, slower)": expected until a start has used it. */
    fun runsOn(status: LocalModelService.BackendStatus): String {
        val notes = listOfNotNull(
            "expected".takeIf { !status.confirmed },
            "slower".takeIf { status.backend == LlmBackend.CPU }
        )
        val name = status.backend.name
        return if (notes.isEmpty()) name else "$name (${notes.joinToString(", ")})"
    }
}

/** Asks before the 2.6 GB download uses mobile data. */
@Composable
fun MobileDataDownloadDialog(onDownloadAnyway: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(AiModelText.MOBILE_DATA_TITLE) },
        text = { Text(AiModelText.MOBILE_DATA_MESSAGE) },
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
