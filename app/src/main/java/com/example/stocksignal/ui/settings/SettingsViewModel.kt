package com.example.stocksignal.ui.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.stocksignal.data.settings.AppSettings
import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.settings.NotificationFrequency
import com.example.stocksignal.data.settings.NotificationType
import com.example.stocksignal.data.settings.QuietHours
import com.example.stocksignal.data.settings.ScheduleWindow
import com.example.stocksignal.data.settings.ScheduleWindowType
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.settings.SignalSensitivity
import com.example.stocksignal.data.settings.SnoozeDurationOption
import com.example.stocksignal.data.stooq.network.StooqRequestBlocker
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.notifications.NotificationDiagnosticsRepository
import com.example.stocksignal.notifications.NotificationScheduler
import com.example.stocksignal.notifications.NotificationTestSender
import com.example.stocksignal.notifications.PremarketWindowUtils
import com.example.stocksignal.ui.components.AiModelText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val notificationTestSender: NotificationTestSender,
    private val notificationScheduler: NotificationScheduler,
    private val diagnosticsRepository: NotificationDiagnosticsRepository,
    private val stooqRequestBlocker: StooqRequestBlocker,
    private val localModelService: LocalModelService
) : ViewModel() {

    private val _errorMessage = MutableStateFlow<String?>(null)
    private val _toastMessage = MutableStateFlow<String?>(null)
    private val _modelDownloadProgress = MutableStateFlow<Int?>(null)
    private val _isDownloadingModel = MutableStateFlow(false)
    private val _stooqBlockedMessage = MutableStateFlow<String?>(null)
    private val _askMobileDataForModel = MutableStateFlow(false)
    private val _modelRunsOn = MutableStateFlow<String?>(null)

    val uiState: StateFlow<SettingsUiState> = combine(
        settingsRepository.settingsFlow,
        _errorMessage,
        _toastMessage,
        _modelDownloadProgress,
        _isDownloadingModel,
        _stooqBlockedMessage,
        _askMobileDataForModel,
        _modelRunsOn
    ) { flows: Array<Any?> ->
        val settings = flows[0] as AppSettings
        val error = flows[1] as String?
        val toast = flows[2] as String?
        val downloadProgress = flows[3] as Int?
        val isDownloading = flows[4] as Boolean
        val stooqBlocked = flows[5] as String?
        
        SettingsUiState(
            settings = settings,
            errorMessage = error,
            toastMessage = toast,
            modelDownloadProgress = downloadProgress,
            isDownloadingModel = isDownloading,
            stooqBlockedMessage = stooqBlocked,
            askMobileDataForModel = flows[6] as Boolean,
            modelRunsOn = flows[7] as String?
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState(settings = defaultSettings()))

    init {
        viewModelScope.launch {
            refreshStooqBlockedMessage()
        }
        viewModelScope.launch {
            refreshModelRunsOn()
        }
    }

    /** Settings' "Runs on" line (answer 99); file and preference reads, so off the main thread. */
    private suspend fun refreshModelRunsOn() {
        _modelRunsOn.value = withContext(Dispatchers.IO) { AiModelText.runsOn(localModelService.getBackendStatus()) }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun clearToast() {
        _toastMessage.value = null
    }

    fun clearStooqBlock() {
        viewModelScope.launch {
            stooqRequestBlocker.clearBlock()
            diagnosticsRepository.clearStooqBlocked()
            _stooqBlockedMessage.value = null
            showToast("Stooq block cleared")
        }
    }

    fun refreshStooqBlockedMessage() {
        viewModelScope.launch {
            val info = diagnosticsRepository.getStooqBlockedInfo()
            val now = System.currentTimeMillis()
            if (info.message.isNullOrBlank()) {
                _stooqBlockedMessage.value = null
                return@launch
            }
            val blockedUntil = info.blockedUntilMillis
            if (blockedUntil != null && blockedUntil <= now) {
                diagnosticsRepository.clearStooqBlocked()
                _stooqBlockedMessage.value = null
                return@launch
            }
            _stooqBlockedMessage.value = info.message
        }
    }

    private fun showToast(message: String) {
        _toastMessage.value = message
    }

    fun setHoldingPeriod(period: HoldingPeriod) {
        viewModelScope.launch {
            try {
                settingsRepository.setHoldingPeriod(period)
                showToast("Holding period updated")
            } catch (e: Exception) {
                Log.e(TAG, "Error setting holding period to $period", e)
                _errorMessage.value = "Failed to save holding period: ${e.message}"
            }
        }
    }

    fun setFrequency(frequency: NotificationFrequency) {
        viewModelScope.launch {
            try {
                settingsRepository.setFrequency(frequency)
                // Also reschedule alarms when frequency changes
                val settings = settingsRepository.settingsFlow.first()
                notificationScheduler.schedule(settings)
                val label = when (frequency) {
                    NotificationFrequency.THREE_PER_DAY -> "3x/day"
                    NotificationFrequency.ONE_PER_DAY -> "1x/day"
                    NotificationFrequency.ONE_PER_WEEK -> "1x/week"
                    NotificationFrequency.ONLY_WHEN_OPEN -> "Only when open"
                    NotificationFrequency.DEV_FIVE_MINUTES -> "DEV mode (5min)"
                }
                showToast("Frequency: $label - alarms rescheduled")
                Log.d(TAG, "Frequency changed to $frequency, alarms rescheduled")
            } catch (e: Exception) {
                Log.e(TAG, "Error setting frequency to $frequency", e)
                _errorMessage.value = "Failed to save frequency: ${e.message}"
            }
        }
    }

    fun toggleNotificationType(type: NotificationType, enabled: Boolean) {
        val current = uiState.value.settings.notificationTypes
        val updated = if (enabled) current + type else current - type
        viewModelScope.launch {
            try {
                settingsRepository.setNotificationTypes(updated)
                val action = if (enabled) "enabled" else "disabled"
                showToast("${type.name.lowercase().replaceFirstChar { it.uppercase() }} $action")
            } catch (e: Exception) {
                Log.e(TAG, "Error toggling notification type $type", e)
                _errorMessage.value = "Failed to save: ${e.message}"
            }
        }
    }

    fun setQuietHoursEnabled(enabled: Boolean) {
        val current = uiState.value.settings.quietHours
        viewModelScope.launch {
            try {
                settingsRepository.setQuietHours(current.copy(enabled = enabled))
                _errorMessage.value = null
                showToast("Quiet hours ${if (enabled) "enabled" else "disabled"}")
            } catch (e: Exception) {
                Log.e(TAG, "Error setting quiet hours enabled to $enabled", e)
                _errorMessage.value = "Failed to save quiet hours setting: ${e.message}"
            }
        }
    }

    fun setQuietHours(start: String, end: String) {
        val current = uiState.value.settings.quietHours
        viewModelScope.launch {
            try {
                settingsRepository.setQuietHours(current.copy(start = start, end = end))
                _errorMessage.value = null
                showToast("Quiet hours: $start - $end")
            } catch (e: Exception) {
                Log.e(TAG, "Error setting quiet hours to $start - $end", e)
                _errorMessage.value = "Failed to save quiet hours: ${e.message}"
            }
        }
    }

    fun updateScheduleWindow(updated: ScheduleWindow) {
        val current = uiState.value.settings.scheduleWindows
        val next = current.map { window -> if (window.id == updated.id) updated else window }
        viewModelScope.launch {
            try {
                settingsRepository.setScheduleWindows(next)
                _errorMessage.value = null
                showToast("Schedule window updated")
            } catch (e: Exception) {
                Log.e(TAG, "Error updating schedule window ${updated.id}", e)
                _errorMessage.value = "Failed to save schedule window: ${e.message}"
            }
        }
    }

    fun setSignalSensitivity(sensitivity: SignalSensitivity) {
        viewModelScope.launch {
            try {
                settingsRepository.setSignalSensitivity(sensitivity)
                _errorMessage.value = null
                showToast("Signal sensitivity updated")
            } catch (e: Exception) {
                Log.e(TAG, "Error setting signal sensitivity to $sensitivity", e)
                _errorMessage.value = "Failed to save signal sensitivity: ${e.message}"
            }
        }
    }

    fun setWeeklyDay(day: DayOfWeek) {
        viewModelScope.launch {
            try {
                settingsRepository.setWeeklyDay(day)
                _errorMessage.value = null
            } catch (e: Exception) {
                Log.e(TAG, "Error setting weekly day to $day", e)
                _errorMessage.value = "Failed to save weekly day: ${e.message}"
            }
        }
    }

    fun setSnoozeDuration(duration: SnoozeDurationOption) {
        viewModelScope.launch {
            try {
                settingsRepository.setSnoozeDuration(duration)
                _errorMessage.value = null
            } catch (e: Exception) {
                Log.e(TAG, "Error setting snooze duration to $duration", e)
                _errorMessage.value = "Failed to save snooze duration: ${e.message}"
            }
        }
    }

    fun setImmediatePostsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            try {
                settingsRepository.setImmediatePostsEnabled(enabled)
                _errorMessage.value = null
            } catch (e: Exception) {
                Log.e(TAG, "Error setting immediate posts enabled to $enabled", e)
                _errorMessage.value = "Failed to save immediate posts setting: ${e.message}"
            }
        }
    }

    fun deleteAiModel() {
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                localModelService.deleteLocalModel()
            }
            if (!success) {
                _errorMessage.value = "Failed to delete the AI model."
            } else {
                Log.i(TAG, "AI model deleted.")
            }
            refreshModelRunsOn()
        }
    }

    fun setAiThinkingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            try {
                settingsRepository.setAiThinkingEnabled(enabled)
                _errorMessage.value = null
            } catch (e: Exception) {
                Log.e(TAG, "Error setting AI thinking enabled to $enabled", e)
                _errorMessage.value = "Failed to save the thinking setting: ${e.message}"
            }
        }
    }

    fun sendTestNotification() {
        viewModelScope.launch {
            try {
                val notificationId = notificationTestSender.sendTestNotification()
                if (notificationId == 0) {
                    Log.w(TAG, "Test notification failed to post.")
                    _errorMessage.value = "Failed to post test notification."
                } else {
                    Log.d(TAG, "Test notification posted with id=$notificationId")
                    _errorMessage.value = null
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error posting test notification", e)
                _errorMessage.value = "Failed to post test notification: ${e.message}"
            }
        }
    }

    fun checkWorkerStatus() {
        viewModelScope.launch {
            try {
                val settings = settingsRepository.settingsFlow.first()
                val windows = PremarketWindowUtils.windowsForFrequency(settings)
                val windowIds = windows.map { it.id }.toSet()
                val nowMillis = System.currentTimeMillis()
                val runInfoByWindow = diagnosticsRepository.getWindowRunInfo(windowIds)
                val preNotifyRunInfoByWindow = diagnosticsRepository.getWindowPreNotifyRunInfo(windowIds)
                val nextRuns = diagnosticsRepository.getNextWindowRunTimes(windowIds)
                val preNotifyRuns = diagnosticsRepository.getWindowPreNotifyNextRuns(windowIds)
                val robotsNext = diagnosticsRepository.getRobotsNextRun()
                val robotsRunInfo = diagnosticsRepository.getRobotsRunInfo()
                val exactAllowed = diagnosticsRepository.getLastExactAlarmAllowed()
                val stooqBlockedInfo = diagnosticsRepository.getStooqBlockedInfo()
                val stooqTimeoutStreak = diagnosticsRepository.getStooqTimeoutStreakInfo()
                val stooqRequests = diagnosticsRepository.getStooqRequestLog()
                val workerLog = diagnosticsRepository.getBackgroundWorkerLog()
                val serialGateLog = diagnosticsRepository.getSerialGateMetricsLog()
                val alarmScheduleError = diagnosticsRepository.getAlarmScheduleErrorInfo()
                val premarketKeys = diagnosticsRepository.getScheduledPremarketKeys()
                val premarketNextRuns = diagnosticsRepository.getPremarketNextRuns(premarketKeys)
                val premarketRunInfo = diagnosticsRepository.getPremarketRunInfo(premarketKeys)

                val status = buildString {
                    appendLine("📊 Alarm Schedule Status:")
                    appendLine()
                    if (windowIds.isEmpty()) {
                        appendLine("❌ No notification windows scheduled.")
                        appendLine("   Background notifications are disabled.")
                    } else {
                        appendLine("✓ ${windowIds.size} notification window alarm(s) scheduled")
                        windows.forEachIndexed { idx, window ->
                            appendLine("   Window ${idx + 1}: ${window.id}")
                            val nextRun = nextRuns[window.id]
                            appendLine("     Next run: ${formatNextRun(nextRun, nowMillis)}")
                            val preNotify = preNotifyRuns[window.id]
                            if (preNotify != null) {
                                appendLine("     Pre-notify: ${formatNextRun(preNotify, nowMillis)}")
                            }
                            val preNotifyRunInfo = preNotifyRunInfoByWindow[window.id]
                            appendLine(
                                "     Pre-notify last: ${formatLastRun(preNotifyRunInfo?.lastRunAtMillis, nowMillis)}"
                            )
                            if (!preNotifyRunInfo?.lastResult.isNullOrBlank()) {
                                appendLine("     Pre-notify result: ${preNotifyRunInfo?.lastResult}")
                            }
                            if (!preNotifyRunInfo?.lastReason.isNullOrBlank()) {
                                appendLine("     Pre-notify reason: ${preNotifyRunInfo?.lastReason}")
                            }
                            val runInfo = runInfoByWindow[window.id]
                            appendLine(
                                "     Last run: ${formatLastRun(runInfo?.lastRunAtMillis, nowMillis)}"
                            )
                            if (!runInfo?.lastResult.isNullOrBlank()) {
                                appendLine("     Last result: ${runInfo?.lastResult}")
                            }
                            if (!runInfo?.lastReason.isNullOrBlank()) {
                                appendLine("     Last reason: ${runInfo?.lastReason}")
                            }
                        }
                    }
                    if (premarketKeys.isNotEmpty()) {
                        appendLine()
                        appendLine("Premarket samples: ${premarketKeys.size}")
                        premarketKeys.sorted().forEach { key ->
                            appendLine("   Sample: $key")
                            val nextRun = premarketNextRuns[key]
                            appendLine("     Next run: ${formatNextRun(nextRun, nowMillis)}")
                            val runInfo = premarketRunInfo[key]
                            appendLine(
                                "     Last start: ${formatLastRun(runInfo?.lastStartAtMillis, nowMillis)}"
                            )
                            if (!runInfo?.lastResult.isNullOrBlank()) {
                                appendLine("     Last result: ${runInfo?.lastResult}")
                            }
                            if (!runInfo?.lastCandleLabel.isNullOrBlank()) {
                                appendLine("     Candle: ${runInfo?.lastCandleLabel}")
                            }
                            val upserted = runInfo?.lastUpsertedCount
                            val quotes = runInfo?.lastQuoteCount
                            if (upserted != null || quotes != null) {
                                appendLine("     Upserted: ${upserted ?: 0}/${quotes ?: 0}")
                            }
                            val errors = runInfo?.lastErrorCount ?: 0
                            if (errors > 0) {
                                appendLine("     Errors: $errors")
                            }
                            if (!runInfo?.lastReason.isNullOrBlank()) {
                                appendLine("     Reason: ${runInfo?.lastReason}")
                            }
                        }
                    }
                    appendLine()
                    if (robotsNext != null) {
                        appendLine("Robots.txt next check: ${formatNextRun(robotsNext, nowMillis)}")
                    }
                    appendLine("Robots.txt last run: ${formatLastRun(robotsRunInfo.lastRunAtMillis, nowMillis)}")
                    if (!robotsRunInfo.lastResult.isNullOrBlank()) {
                        appendLine("Robots.txt last result: ${robotsRunInfo.lastResult}")
                    }
                    if (!robotsRunInfo.lastReason.isNullOrBlank()) {
                        appendLine("Robots.txt last reason: ${robotsRunInfo.lastReason}")
                    }
                    val stooqMessage = stooqBlockedInfo.message
                    val stooqUntil = stooqBlockedInfo.blockedUntilMillis
                    if (!stooqMessage.isNullOrBlank() && (stooqUntil == null || stooqUntil > nowMillis)) {
                        appendLine("Stooq blocked: $stooqMessage")
                    }
                    if (stooqTimeoutStreak.count > 0) {
                        appendLine(
                            "Stooq timeout streak: ${stooqTimeoutStreak.count}/5 " +
                                "(last: ${formatLastRun(stooqTimeoutStreak.lastAtMillis, nowMillis)})"
                        )
                    }
                    if (stooqRequests.isNotEmpty()) {
                        appendLine()
                        appendLine("Stooq request pacing (recent):")
                        stooqRequests.forEach { entry ->
                            appendLine("  $entry")
                        }
                    }
                    if (workerLog.isNotEmpty()) {
                        appendLine()
                        appendLine("Background worker queue (recent):")
                        workerLog.forEach { entry ->
                            appendLine("  $entry")
                        }
                    }
                    if (serialGateLog.isNotEmpty()) {
                        appendLine()
                        appendLine("Serial gate timing (recent):")
                        serialGateLog.forEach { entry ->
                            appendLine("  $entry")
                        }
                    }
                    if (exactAllowed != null) {
                        appendLine("Exact alarms allowed: $exactAllowed")
                    }
                    if (!alarmScheduleError.reason.isNullOrBlank()) {
                        appendLine(
                            "Alarm schedule error: " +
                                "${formatLastRun(alarmScheduleError.lastAtMillis, nowMillis)} - " +
                                alarmScheduleError.reason
                        )
                    }
                    appendLine()
                    appendLine("💡 Tap 'Force schedule' to reschedule alarms now")
                }
                
                Log.d(TAG, status)
                _errorMessage.value = status
                refreshStooqBlockedMessage()
            } catch (e: Exception) {
                Log.e(TAG, "Error checking alarm status", e)
                _errorMessage.value = "Error checking status: ${e.message}"
            }
        }
    }

    fun forceScheduleWorkers() {
        viewModelScope.launch {
            try {
                val settings = settingsRepository.settingsFlow.first()
                notificationScheduler.schedule(settings, force = true)
                _errorMessage.value = "✓ Alarms scheduled! Frequency: ${settings.frequency}, Types: ${settings.notificationTypes.joinToString()}"
                Log.d(TAG, "Force scheduled alarms for frequency: ${settings.frequency}")
            } catch (e: Exception) {
                Log.e(TAG, "Error force scheduling alarms", e)
                _errorMessage.value = "Failed to schedule alarms: ${e.message}"
            }
        }
    }

    private fun formatNextRun(nextRunAtMillis: Long?, nowMillis: Long): String {
        if (nextRunAtMillis == null) return "unknown"
        val diffMillis = nextRunAtMillis - nowMillis
        if (diffMillis <= 0) {
            return "due now"
        }
        val minutes = (diffMillis + 59_999) / 60_000
        val hours = minutes / 60
        val mins = minutes % 60
        return if (hours > 0) {
            "in ${hours}h ${mins}m"
        } else {
            val unit = if (minutes == 1L) "minute" else "minutes"
            "in $minutes $unit"
        }
    }

    private fun formatLastRun(lastRunAtMillis: Long?, nowMillis: Long): String {
        if (lastRunAtMillis == null) return "never"
        val diffMillis = nowMillis - lastRunAtMillis
        if (diffMillis < 0) return "in the future"
        val minutes = diffMillis / 60_000
        if (minutes < 1) return "just now"
        if (minutes < 60) return "${minutes}m ago"
        val hours = minutes / 60
        if (hours < 24) return "${hours}h ago"
        val days = hours / 24
        return "${days}d ago"
    }

    private fun defaultSettings(): AppSettings {
        return AppSettings(
            frequency = NotificationFrequency.THREE_PER_DAY,
            notificationTypes = setOf(
                NotificationType.WATCHLIST,
                NotificationType.MARKET_MOVERS,
                NotificationType.DIGESTS
            ),
            quietHours = QuietHours(
                enabled = false,
                start = "22:00",
                end = "07:00"
            ),
            scheduleWindows = listOf(
                ScheduleWindow(
                    id = "market_open_minus_10",
                    type = ScheduleWindowType.MARKET_OPEN_MINUS,
                    hour = null,
                    minute = null,
                    zoneId = "America/New_York",
                    offsetMinutes = -10
                ),
                ScheduleWindow(
                    id = "local_1100",
                    type = ScheduleWindowType.FIXED_LOCAL,
                    hour = 11,
                    minute = 0,
                    zoneId = null,
                    offsetMinutes = null
                ),
                ScheduleWindow(
                    id = "local_1400",
                    type = ScheduleWindowType.FIXED_LOCAL,
                    hour = 14,
                    minute = 0,
                    zoneId = null,
                    offsetMinutes = null
                )
            ),
            weeklyDay = DayOfWeek.MONDAY,
            snoozeDuration = SnoozeDurationOption.TWENTY_FOUR_HOURS,
            signalSensitivity = SignalSensitivity(
                minScoreForNotify = 60,
                strongBuyThreshold = 60,
                strongSellThreshold = -60
            ),
            selectedChartRange = ChartRange.SIX_MONTH,
            holdingPeriod = HoldingPeriod.MONTHS,
            immediatePostsEnabled = false,
            onboardingCompleted = false
        )
    }

    fun getModelInfo(): Pair<String, String> {
        val path = localModelService.getLocalModelFilePath()
        val file = java.io.File(path)
        val exists = file.exists()
        val size = if (exists) {
            val bytes = file.length()
            "%.1f MB".format(bytes / (1024.0 * 1024.0))
        } else {
            "Not downloaded"
        }
        return Pair(localModelService.getLocalModelLabel(), size)
    }

    fun isModelDownloaded(): Boolean {
        val path = localModelService.getLocalModelFilePath()
        return java.io.File(path).exists()
    }

    fun downloadModel() = startModelDownload(allowMobileData = false)

    /** The user chose "Download anyway" off Wi-Fi (answer 98). */
    fun downloadModelOnMobileData() {
        _askMobileDataForModel.value = false
        startModelDownload(allowMobileData = true)
    }

    fun cancelMobileDataDownload() {
        _askMobileDataForModel.value = false
    }

    private fun startModelDownload(allowMobileData: Boolean) {
        viewModelScope.launch {
            try {
                when (localModelService.checkBeforeDownload()) {
                    DownloadCheck.NOT_ENOUGH_SPACE -> {
                        _errorMessage.value = AiModelText.notEnoughSpace(localModelService.getLocalModelRequiredBytes())
                        return@launch
                    }
                    DownloadCheck.NOT_ON_WIFI -> if (!allowMobileData) {
                        _askMobileDataForModel.value = true
                        return@launch
                    }
                    DownloadCheck.READY -> Unit
                }
                _isDownloadingModel.value = true
                _modelDownloadProgress.value = 0
                val success = localModelService.downloadLocalModel { progress ->
                    _modelDownloadProgress.value = progress
                }
                
                if (success) {
                    showToast("Model downloaded successfully")
                    _modelDownloadProgress.value = null
                } else {
                    _errorMessage.value = "Download failed. Please check your connection and try again."
                    _modelDownloadProgress.value = null
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error downloading model", e)
                _errorMessage.value = "Download failed: ${e.message}"
                _modelDownloadProgress.value = null
            } finally {
                _isDownloadingModel.value = false
            }
        }
    }

    companion object {
        private const val TAG = "SettingsViewModel"
    }
}

data class SettingsUiState(
    val settings: AppSettings,
    val errorMessage: String? = null,
    val toastMessage: String? = null,
    val modelDownloadProgress: Int? = null,
    val isDownloadingModel: Boolean = false,
    val stooqBlockedMessage: String? = null,
    /** Not on Wi-Fi: Settings asks before the AI model download uses mobile data. */
    val askMobileDataForModel: Boolean = false,
    /** "GPU", "CPU (slower)", with " (expected)" before the model's first start; null until read. */
    val modelRunsOn: String? = null
)
