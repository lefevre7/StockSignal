package com.example.stocksignal.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.stocksignal.ui.components.AiModelText
import com.example.stocksignal.ui.components.StockCard

/**
 * Settings → AI model (answers 50A–65A, 2026-12-28): the three models with a note by each, the model recommended for this
 * phone right now and why, where the model on the phone runs and its speed test (no GPU/CPU control, 65A), thinking, and
 * delete. Choosing another model downloads it, checks it, then deletes the one on the phone (59A).
 */
@Composable
internal fun AiModelCard(
    aiModels: AiModelsState,
    modelRunsOn: String?,
    thinkingEnabled: Boolean,
    downloadingModelId: String?,
    downloadProgress: Int?,
    onAiThinkingToggle: (Boolean) -> Unit,
    onDownloadAiModel: (String) -> Unit,
    onRunSpeedTest: () -> Unit,
    onDeleteAiModel: () -> Unit
) {
    var confirming by remember { mutableStateOf<AiModelRowState?>(null) }

    StockCard {
        SettingsSectionHeader(text = "AI model")
        Spacer(modifier = Modifier.height(6.dp))
        Text(text = AiModelText.MODELS_INTRO, style = MaterialTheme.typography.bodySmall)
        aiModels.recommendationTitle?.let { title ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("settings_ai_recommendation")
            )
            aiModels.recommendationReason?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("settings_ai_recommendation_reason")
                )
            }
        }
        aiModels.rows.forEach { row ->
            Spacer(modifier = Modifier.height(8.dp))
            HorizontalDivider()
            Column(modifier = Modifier.padding(top = 8.dp).testTag("settings_ai_model_${row.id}")) {
                val tags = listOfNotNull("on this phone".takeIf { row.onPhone }, "recommended".takeIf { row.recommended })
                Text(
                    text = row.label + if (tags.isEmpty()) "" else " (${tags.joinToString(", ")})",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(text = row.note, style = MaterialTheme.typography.bodySmall)
                Text(
                    text = row.source,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                row.thinkingWarning?.let { warning ->
                    Text(
                        text = warning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("settings_ai_thinking_warning_${row.id}")
                    )
                }
                row.attribution?.let { Text(text = it, style = MaterialTheme.typography.labelSmall) }
                if (downloadingModelId == row.id && downloadProgress != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(text = "Downloading: $downloadProgress%", style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(
                        progress = { downloadProgress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else if (!row.onPhone) {
                    TextButton(
                        onClick = { confirming = row },
                        enabled = downloadingModelId == null,
                        modifier = Modifier.testTag("settings_ai_download_${row.id}")
                    ) {
                        Text(if (aiModels.hasModel) "Download and switch" else "Download")
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        HorizontalDivider()
        if (modelRunsOn != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Runs on: $modelRunsOn",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("settings_ai_runs_on")
            )
        }
        aiModels.speedTest?.let { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("settings_ai_speed_test")
            )
            if (!aiModels.speedTestRunning) {
                TextButton(onClick = onRunSpeedTest, modifier = Modifier.testTag("settings_ai_speed_test_run")) {
                    Text("Test speed again")
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "Think before scoring", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "More careful, but about 3 to 6 times slower per stock.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(
                checked = thinkingEnabled,
                onCheckedChange = onAiThinkingToggle,
                modifier = Modifier.testTag("settings_ai_thinking")
            )
        }
        if (aiModels.hasModel) {
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = onDeleteAiModel, modifier = Modifier.testTag("settings_ai_delete")) {
                Text("Delete AI model")
            }
        }
    }

    confirming?.let { row ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text("Download ${row.label}?") },
            text = {
                Text(
                    "This downloads ${row.downloadSize} over the network." +
                        if (aiModels.hasModel) " Once it is checked, the model on this phone is deleted: the app keeps one at a time." else ""
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = null
                        onDownloadAiModel(row.id)
                    },
                    modifier = Modifier.testTag("settings_ai_download_confirm")
                ) {
                    Text("Download")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
