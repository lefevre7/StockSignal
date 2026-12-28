package com.example.stocksignal.ui.settings

import android.util.Log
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
import com.example.stocksignal.data.translation.LlmBackend
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.BackendStatus
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import com.example.stocksignal.data.translation.LocalModelService.SpeedTestState
import com.example.stocksignal.data.translation.AiModelAdvisor
import com.example.stocksignal.data.translation.DeviceState
import com.example.stocksignal.data.translation.LocalModelSpec
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.notifications.NotificationDiagnosticsRepository
import com.example.stocksignal.notifications.NotificationScheduler
import com.example.stocksignal.notifications.NotificationTestSender
import com.example.stocksignal.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import java.io.File
import java.time.DayOfWeek
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val settingsRepository = mockk<SettingsRepository>()
    private val notificationTestSender = mockk<NotificationTestSender>()
    private val notificationScheduler = mockk<NotificationScheduler>()
    private val diagnosticsRepository = mockk<NotificationDiagnosticsRepository>()
    private val stooqRequestBlocker = mockk<StooqRequestBlocker>()
    private val localModelService = mockk<LocalModelService>()

    private lateinit var settingsFlow: MutableStateFlow<AppSettings>

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>(), any<Throwable>()) } returns 0
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0

        settingsFlow = MutableStateFlow(testSettings())

        every { settingsRepository.settingsFlow } returns settingsFlow
        coEvery { settingsRepository.setHoldingPeriod(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(holdingPeriod = firstArg())
        }
        coEvery { settingsRepository.setFrequency(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(frequency = firstArg())
        }
        coEvery { settingsRepository.setNotificationTypes(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(notificationTypes = firstArg())
        }
        coEvery { settingsRepository.setQuietHours(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(quietHours = firstArg())
        }
        coEvery { settingsRepository.setScheduleWindows(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(scheduleWindows = firstArg())
        }
        coEvery { settingsRepository.setWeeklyDay(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(weeklyDay = firstArg())
        }
        coEvery { settingsRepository.setSnoozeDuration(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(snoozeDuration = firstArg())
        }
        coEvery { settingsRepository.setSignalSensitivity(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(signalSensitivity = firstArg())
        }
        coEvery { settingsRepository.setSelectedChartRange(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(selectedChartRange = firstArg())
        }
        coEvery { settingsRepository.setImmediatePostsEnabled(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(immediatePostsEnabled = firstArg())
        }
        coEvery { settingsRepository.setAiThinkingEnabled(any()) } answers {
            settingsFlow.value = settingsFlow.value.copy(aiThinkingEnabled = firstArg())
        }

        coEvery { notificationScheduler.schedule(any(), any()) } just runs
        coEvery { notificationTestSender.sendTestNotification() } returns 7

        coEvery { diagnosticsRepository.getStooqBlockedInfo() } returns
            NotificationDiagnosticsRepository.StooqBlockedInfo(null, null, null)
        coEvery { diagnosticsRepository.clearStooqBlocked() } just runs
        coEvery { diagnosticsRepository.getWindowRunInfo(any()) } returns emptyMap()
        coEvery { diagnosticsRepository.getWindowPreNotifyRunInfo(any()) } returns emptyMap()
        coEvery { diagnosticsRepository.getNextWindowRunTimes(any()) } returns emptyMap()
        coEvery { diagnosticsRepository.getWindowPreNotifyNextRuns(any()) } returns emptyMap()
        coEvery { diagnosticsRepository.getRobotsNextRun() } returns null
        coEvery { diagnosticsRepository.getRobotsRunInfo() } returns
            NotificationDiagnosticsRepository.RobotsRunInfo(null, null, null)
        coEvery { diagnosticsRepository.getLastExactAlarmAllowed() } returns null
        coEvery { diagnosticsRepository.getStooqTimeoutStreakInfo() } returns
            NotificationDiagnosticsRepository.StooqTimeoutStreakInfo(0, null)
        coEvery { diagnosticsRepository.getStooqRequestLog() } returns emptyList()
        coEvery { diagnosticsRepository.getBackgroundWorkerLog() } returns emptyList()
        coEvery { diagnosticsRepository.getSerialGateMetricsLog() } returns emptyList()
        coEvery { diagnosticsRepository.getAlarmScheduleErrorInfo() } returns
            NotificationDiagnosticsRepository.AlarmScheduleErrorInfo(null, null)
        coEvery { diagnosticsRepository.getScheduledPremarketKeys() } returns emptySet()
        coEvery { diagnosticsRepository.getPremarketNextRuns(any()) } returns emptyMap()
        coEvery { diagnosticsRepository.getPremarketRunInfo(any()) } returns emptyMap()

        every { stooqRequestBlocker.clearBlock() } just runs

        every { localModelService.getLocalModelFilePath() } returns "/tmp/stocksignal-missing-model.litertlm"
        coEvery { localModelService.deleteLocalModel() } returns true
        coEvery { localModelService.downloadLocalModel(any(), any()) } answers {
            secondArg<(Int) -> Unit>().invoke(100)
            true
        }
        coEvery { localModelService.checkBeforeDownload(any()) } returns DownloadCheck.READY
        every { localModelService.getBackendStatus() } returns BackendStatus(LlmBackend.GPU, confirmed = false)
        every { localModelService.getModels() } returns LocalModelSpec.ALL
        every { localModelService.getActiveModel() } returns null
        every { localModelService.recommendModel() } returns AiModelAdvisor.recommend(s21Fe)
        every { localModelService.getSpeedTestResult() } returns null
        every { localModelService.speedTestState } returns speedTestState
        every { localModelService.startSpeedTest() } just runs
    }

    /** The owner's Galaxy S21 FE as its results reported it: 5,365 MB, 1,677 MB free, a GPU that works. */
    private val s21Fe = DeviceState(totalMemoryMb = 5_365, availableMemoryMb = 1_677, gpuBlockedReason = null)
    private val speedTestState = MutableStateFlow<SpeedTestState>(SpeedTestState.Idle)

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun `init loads stooq block message`() = runTest(mainDispatcherRule.dispatcher) {
        val blockedUntil = System.currentTimeMillis() + 60_000
        coEvery { diagnosticsRepository.getStooqBlockedInfo() } returns
            NotificationDiagnosticsRepository.StooqBlockedInfo(
                blockedAtMillis = blockedUntil - 10_000,
                blockedUntilMillis = blockedUntil,
                message = "Requests paused until tomorrow at 07:24."
            )

        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        assertEquals(
            "Requests paused until tomorrow at 07:24.",
            viewModel.uiState.value.stooqBlockedMessage
        )
    }

    @Test
    fun `settings mutators update settings flow and toast state`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.setHoldingPeriod(HoldingPeriod.YEARS)
        advanceUntilIdle()
        viewModel.toggleNotificationType(NotificationType.DIGESTS, enabled = false)
        advanceUntilIdle()
        viewModel.setQuietHoursEnabled(true)
        advanceUntilIdle()
        viewModel.setQuietHours("21:00", "06:00")
        advanceUntilIdle()
        viewModel.updateScheduleWindow(settingsFlow.value.scheduleWindows.first().copy(hour = 10))
        advanceUntilIdle()
        viewModel.setSignalSensitivity(
            settingsFlow.value.signalSensitivity.copy(minScoreForNotify = 75)
        )
        advanceUntilIdle()
        viewModel.setWeeklyDay(DayOfWeek.FRIDAY)
        advanceUntilIdle()
        viewModel.setSnoozeDuration(SnoozeDurationOption.FIVE_HOURS)
        advanceUntilIdle()
        viewModel.setImmediatePostsEnabled(true)
        advanceUntilIdle()

        val state = viewModel.uiState.value.settings
        assertEquals(HoldingPeriod.YEARS, state.holdingPeriod)
        assertFalse(state.notificationTypes.contains(NotificationType.DIGESTS))
        assertTrue(state.quietHours.enabled)
        assertEquals("21:00", state.quietHours.start)
        assertEquals("06:00", state.quietHours.end)
        assertEquals(10, state.scheduleWindows.first().hour)
        assertEquals(75, state.signalSensitivity.minScoreForNotify)
        assertEquals(DayOfWeek.FRIDAY, state.weeklyDay)
        assertEquals(SnoozeDurationOption.FIVE_HOURS, state.snoozeDuration)
        assertTrue(state.immediatePostsEnabled)
        assertEquals("Signal sensitivity updated", viewModel.uiState.value.toastMessage)
        assertNull(viewModel.uiState.value.errorMessage)
    }

    @Test
    fun `clear block and notification actions update ui state`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { diagnosticsRepository.getStooqBlockedInfo() } returns
            NotificationDiagnosticsRepository.StooqBlockedInfo(
                blockedAtMillis = System.currentTimeMillis() - 5_000,
                blockedUntilMillis = System.currentTimeMillis() + 30_000,
                message = "Blocked"
            )
        coEvery { notificationTestSender.sendTestNotification() } returnsMany listOf(7, 0)
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.clearStooqBlock()
        advanceUntilIdle()
        viewModel.sendTestNotification()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.errorMessage)

        viewModel.sendTestNotification()
        advanceUntilIdle()

        coVerify { diagnosticsRepository.clearStooqBlocked() }
        assertEquals("Stooq block cleared", viewModel.uiState.value.toastMessage)
        assertNull(viewModel.uiState.value.stooqBlockedMessage)
        assertEquals("Failed to post test notification.", viewModel.uiState.value.errorMessage)
    }

    @Test
    fun `downloading a model shows progress, starts the speed test and reports a failed delete`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { localModelService.deleteLocalModel() } returns false
        val progress = mutableListOf<Int?>()
        coEvery { localModelService.downloadLocalModel(LocalModelSpec.BONSAI_2_2B, any()) } answers {
            secondArg<(Int) -> Unit>().invoke(25)
            secondArg<(Int) -> Unit>().invoke(100)
            true
        }
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.downloadModel("not-a-model")
        advanceUntilIdle()
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any(), any()) }

        viewModel.downloadModel(LocalModelSpec.BONSAI_2_2B.id)
        advanceUntilIdle()
        assertEquals("Bonsai 2 2B downloaded", viewModel.uiState.value.toastMessage)
        assertFalse(viewModel.uiState.value.isDownloadingModel)
        assertNull(viewModel.uiState.value.modelDownloadProgress)
        assertNull(viewModel.uiState.value.downloadingModelId)
        coVerify { localModelService.checkBeforeDownload(LocalModelSpec.BONSAI_2_2B) }
        io.mockk.verify(exactly = 1) { localModelService.startSpeedTest() }

        viewModel.deleteAiModel()
        advanceUntilIdle()
        waitUntil { viewModel.uiState.value.errorMessage != null }
        assertEquals(
            "Failed to delete the AI model.",
            viewModel.uiState.value.errorMessage
        )
    }

    @Test
    fun `a failed or broken download says so and starts no speed test`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { localModelService.downloadLocalModel(any(), any()) } returns false
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.downloadModel(LocalModelSpec.GEMMA_4_E2B.id)
        advanceUntilIdle()
        assertEquals("Download failed. Please check your connection and try again.", viewModel.uiState.value.errorMessage)

        coEvery { localModelService.downloadLocalModel(any(), any()) } throws IllegalStateException("network down")
        viewModel.downloadModel(LocalModelSpec.GEMMA_4_E2B.id)
        advanceUntilIdle()
        assertEquals("Download failed: network down", viewModel.uiState.value.errorMessage)
        io.mockk.verify(exactly = 0) { localModelService.startSpeedTest() }
    }

    @Test
    fun `the ai model card shows the models, the recommendation and the speed test`() = runTest(mainDispatcherRule.dispatcher) {
        every { localModelService.getActiveModel() } returns LocalModelSpec.GEMMA_4_E2B
        val tested = LocalModelService.SpeedTestResult(
            modelId = LocalModelSpec.GEMMA_4_E2B.id,
            gpu = LocalModelService.BackendSpeed(409.8, 19.5, 1_860),
            cpu = null,
            chosen = LlmBackend.GPU,
            gpuNote = null,
            cpuNote = "it needs about 2.9 GB, more than is free right now"
        )
        every { localModelService.getSpeedTestResult() } returns tested
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()
        // Built on Dispatchers.IO, a real thread that advanceUntilIdle doesn't wait for.
        waitUntil(timeoutMillis = 5_000) { viewModel.uiState.value.aiModels.rows.isNotEmpty() }

        val card = viewModel.uiState.value.aiModels
        assertEquals(listOf("gemma-4-e2b", "bonsai-2-4b", "bonsai-2-2b"), card.rows.map { it.id })
        assertTrue(card.hasModel)
        assertEquals("Recommended for this phone right now: Gemma 4 E2B on the GPU", card.recommendationTitle)
        assertTrue(card.rows.first().onPhone && card.rows.first().recommended)
        assertTrue(card.speedTest!!.startsWith("Speed test on this phone: GPU 410 / 19.5 tokens a second"))

        // A speed test starting changes the card.
        speedTestState.value = SpeedTestState.Running
        waitUntil(timeoutMillis = 5_000) { viewModel.uiState.value.aiModels.speedTestRunning }
        assertEquals("Testing speed on this phone…", viewModel.uiState.value.aiModels.speedTest)

        viewModel.runSpeedTest()
        io.mockk.verify(exactly = 1) { localModelService.startSpeedTest() }
    }

    @Test
    fun `ai thinking switch saves the choice and reports a failure`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.settings.aiThinkingEnabled)

        viewModel.setAiThinkingEnabled(true)
        advanceUntilIdle()
        waitUntil { viewModel.uiState.value.settings.aiThinkingEnabled }
        coVerify { settingsRepository.setAiThinkingEnabled(true) }

        coEvery { settingsRepository.setAiThinkingEnabled(any()) } throws IllegalStateException("disk full")
        viewModel.setAiThinkingEnabled(false)
        advanceUntilIdle()
        waitUntil { viewModel.uiState.value.errorMessage != null }
        assertEquals("Failed to save the thinking setting: disk full", viewModel.uiState.value.errorMessage)
    }

    @Test
    fun `off wi-fi the download asks first, then runs or stops`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { localModelService.checkBeforeDownload(any()) } returns DownloadCheck.NOT_ON_WIFI
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.downloadModelOnMobileData() // nothing waiting: nothing happens
        viewModel.downloadModel(LocalModelSpec.BONSAI_2_2B.id)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.askMobileDataForModel)
        assertEquals(
            "Bonsai 2 2B is a 519 MB download. On mobile data it can use a lot of your data plan.",
            viewModel.uiState.value.mobileDataMessage
        )
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any(), any()) }

        viewModel.cancelMobileDataDownload()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.askMobileDataForModel)
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any(), any()) }

        viewModel.downloadModel(LocalModelSpec.BONSAI_2_2B.id)
        advanceUntilIdle()
        viewModel.downloadModelOnMobileData()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.askMobileDataForModel)
        assertEquals("Bonsai 2 2B downloaded", viewModel.uiState.value.toastMessage)
        coVerify(exactly = 1) { localModelService.downloadLocalModel(LocalModelSpec.BONSAI_2_2B, any()) }
    }

    @Test
    fun `too little free space stops the download with the space it needs`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { localModelService.checkBeforeDownload(any()) } returns DownloadCheck.NOT_ENOUGH_SPACE
        every { localModelService.getLocalModelRequiredBytes(any()) } returns 3_105_777_254L
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.downloadModel(LocalModelSpec.GEMMA_4_E2B.id)
        advanceUntilIdle()

        assertEquals("Not enough free space: the AI model needs 3.1 GB free.", viewModel.uiState.value.errorMessage)
        assertFalse(viewModel.uiState.value.isDownloadingModel)
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any(), any()) }
    }

    @Test
    fun `runs-on line shows the remembered backend and refreshes after a delete`() = runTest(mainDispatcherRule.dispatcher) {
        every { localModelService.getBackendStatus() } returns BackendStatus(LlmBackend.CPU, confirmed = true)
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()
        // Read on Dispatchers.IO, a real thread that advanceUntilIdle doesn't wait for.
        waitUntil(timeoutMillis = 5_000) { viewModel.uiState.value.modelRunsOn != null }
        assertEquals("CPU (slower)", viewModel.uiState.value.modelRunsOn)

        every { localModelService.getBackendStatus() } returns BackendStatus(LlmBackend.GPU, confirmed = false)
        viewModel.deleteAiModel()
        advanceUntilIdle()
        waitUntil(timeoutMillis = 5_000) { viewModel.uiState.value.modelRunsOn == "GPU (expected)" }
        assertEquals("GPU (expected)", viewModel.uiState.value.modelRunsOn)
    }

    @Test
    fun `deleting the ai model succeeds quietly`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()
        viewModel.deleteAiModel()
        advanceUntilIdle()
        // The delete runs on Dispatchers.IO, a real thread that advanceUntilIdle doesn't wait for.
        io.mockk.coVerify(timeout = 5_000) { localModelService.deleteLocalModel() }
        assertNull(viewModel.uiState.value.errorMessage)
    }

    @Test
    fun `check worker status formats diagnostics summary`() = runTest(mainDispatcherRule.dispatcher) {
        val now = System.currentTimeMillis()
        val settings = testSettings()
        settingsFlow.value = settings

        coEvery { diagnosticsRepository.getWindowRunInfo(any()) } answers {
            firstArg<Set<String>>().associateWith { windowId ->
                NotificationDiagnosticsRepository.WindowRunInfo(
                    lastRunAtMillis = now - 3_600_000,
                    lastResult = "success",
                    lastReason = "window=$windowId"
                )
            }
        }
        coEvery { diagnosticsRepository.getWindowPreNotifyRunInfo(any()) } answers {
            firstArg<Set<String>>().associateWith { windowId ->
                NotificationDiagnosticsRepository.WindowPreNotifyRunInfo(
                    lastRunAtMillis = now - 1_800_000,
                    lastResult = "started",
                    lastReason = "pre=$windowId"
                )
            }
        }
        coEvery { diagnosticsRepository.getNextWindowRunTimes(any()) } answers {
            firstArg<Set<String>>().associateWith { now + 3_600_000 }
        }
        coEvery { diagnosticsRepository.getWindowPreNotifyNextRuns(any()) } answers {
            firstArg<Set<String>>().associateWith { now + 1_800_000 }
        }
        coEvery { diagnosticsRepository.getRobotsNextRun() } returns now + 7_200_000
        coEvery { diagnosticsRepository.getRobotsRunInfo() } returns
            NotificationDiagnosticsRepository.RobotsRunInfo(
                lastRunAtMillis = now - 600_000,
                lastResult = "success",
                lastReason = "ok"
            )
        coEvery { diagnosticsRepository.getLastExactAlarmAllowed() } returns true
        coEvery { diagnosticsRepository.getStooqBlockedInfo() } returns
            NotificationDiagnosticsRepository.StooqBlockedInfo(
                blockedAtMillis = now - 300_000,
                blockedUntilMillis = now + 86_400_000,
                message = "Blocked for 24 hours."
            )
        coEvery { diagnosticsRepository.getStooqTimeoutStreakInfo() } returns
            NotificationDiagnosticsRepository.StooqTimeoutStreakInfo(3, now - 120_000)
        coEvery { diagnosticsRepository.getStooqRequestLog() } returns
            listOf("07:05:32.273 GET /q/ wait=4081ms")
        coEvery { diagnosticsRepository.getBackgroundWorkerLog() } returns
            listOf("07:20:00 robots_txt start key=robots_txt_check")
        coEvery { diagnosticsRepository.getSerialGateMetricsLog() } returns
            listOf("07:05:40.710 stooq_http wait=15356ms hold=3585ms")
        coEvery { diagnosticsRepository.getAlarmScheduleErrorInfo() } returns
            NotificationDiagnosticsRepository.AlarmScheduleErrorInfo(
                lastAtMillis = now - 90_000,
                reason = "reschedule requested"
            )
        coEvery { diagnosticsRepository.getScheduledPremarketKeys() } returns
            setOf("market_open_minus_10:0")
        coEvery { diagnosticsRepository.getPremarketNextRuns(any()) } returns
            mapOf("market_open_minus_10:0" to now + 600_000)
        coEvery { diagnosticsRepository.getPremarketRunInfo(any()) } returns
            mapOf(
                "market_open_minus_10:0" to NotificationDiagnosticsRepository.PremarketRunInfo(
                    lastStartAtMillis = now - 900_000,
                    lastRunAtMillis = now - 840_000,
                    lastResult = "success",
                    lastReason = "quotes ok",
                    lastCandleLabel = "2026-03-31 08:50",
                    lastUpsertedCount = 1,
                    lastQuoteCount = 2,
                    lastErrorCount = 0
                )
            )

        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.checkWorkerStatus()
        advanceUntilIdle()

        val status = viewModel.uiState.value.errorMessage
        assertNotNull(status)
        assertTrue(status!!.contains("Alarm Schedule Status:"))
        assertTrue(status.contains("Window 1: market_open_minus_10"))
        assertTrue(status.contains("Premarket samples: 1"))
        assertTrue(status.contains("Robots.txt last result: success"))
        assertTrue(status.contains("Stooq blocked: Blocked for 24 hours."))
        assertTrue(status.contains("Stooq request pacing (recent):"))
        assertTrue(status.contains("Background worker queue (recent):"))
        assertTrue(status.contains("Serial gate timing (recent):"))
        assertTrue(status.contains("Exact alarms allowed: true"))
        assertTrue(status.contains("Tap 'Force schedule' to reschedule alarms now"))
    }

    @Test
    fun `frequency and force schedule success and failure paths update messages`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = createViewModel()
        startUiStateCollection(viewModel)
        advanceUntilIdle()

        viewModel.setFrequency(NotificationFrequency.ONE_PER_DAY)
        advanceUntilIdle()
        assertEquals(NotificationFrequency.ONE_PER_DAY, viewModel.uiState.value.settings.frequency)
        assertTrue(viewModel.uiState.value.toastMessage!!.contains("1x/day"))
        coVerify {
            notificationScheduler.schedule(
                match { it.frequency == NotificationFrequency.ONE_PER_DAY },
                false
            )
        }

        coEvery { notificationScheduler.schedule(any(), true) } throws IllegalStateException("boom")
        viewModel.forceScheduleWorkers()
        advanceUntilIdle()
        assertEquals(
            "Failed to schedule alarms: boom",
            viewModel.uiState.value.errorMessage
        )
    }

    private fun createViewModel(): SettingsViewModel {
        return SettingsViewModel(
            settingsRepository = settingsRepository,
            notificationTestSender = notificationTestSender,
            notificationScheduler = notificationScheduler,
            diagnosticsRepository = diagnosticsRepository,
            stooqRequestBlocker = stooqRequestBlocker,
            localModelService = localModelService
        )
    }

    private fun TestScope.startUiStateCollection(viewModel: SettingsViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
    }

    private fun TestScope.waitUntil(
        timeoutMillis: Long = 1_000L,
        predicate: () -> Boolean
    ) {
        val deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000
        while (!predicate() && System.nanoTime() < deadlineNanos) {
            advanceUntilIdle()
            Thread.sleep(10)
        }
        advanceUntilIdle()
    }

    private fun testSettings(
        frequency: NotificationFrequency = NotificationFrequency.THREE_PER_DAY
    ): AppSettings {
        return AppSettings(
            frequency = frequency,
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
            immediatePostsEnabled = false,
            onboardingCompleted = true,
            holdingPeriod = HoldingPeriod.MONTHS
        )
    }
}
