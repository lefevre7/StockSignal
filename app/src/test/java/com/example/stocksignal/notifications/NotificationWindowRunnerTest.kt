package com.example.stocksignal.notifications

import android.util.Log
import com.example.stocksignal.data.local.entity.WatchlistItemEntity
import com.example.stocksignal.data.local.repository.WatchlistRepository
import com.example.stocksignal.data.repository.SignalsRepository
import com.example.stocksignal.data.repository.StockRepository
import com.example.stocksignal.data.settings.AppSettings
import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.settings.NotificationFrequency
import com.example.stocksignal.data.settings.NotificationType
import com.example.stocksignal.data.settings.QuietHours
import com.example.stocksignal.data.settings.ScheduleWindow
import com.example.stocksignal.data.settings.SignalSensitivity
import com.example.stocksignal.data.settings.SnoozeDurationOption
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.stooq.model.Result as StooqResult
import com.example.stocksignal.data.stooq.repository.MarketMoversRepository
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.data.local.model.MarketMoverItem
import com.example.stocksignal.data.local.model.MarketMoversSnapshot
import com.example.stocksignal.data.stooq.model.MarketMoverDirection
import com.example.stocksignal.domain.model.AlertDirection
import com.example.stocksignal.domain.model.IndicatorAlertJson
import com.example.stocksignal.domain.model.IndicatorAlertSetting
import com.example.stocksignal.domain.model.IndicatorMetric
import com.example.stocksignal.domain.signal.RuleBasedSignalModel
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.SignalResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.DayOfWeek
import java.time.LocalDateTime

/**
 * Unit tests for [NotificationWindowRunner] early-exit paths and key branches
 * not covered by [NotificationWindowWorkerTest].
 */
@RunWith(RobolectricTestRunner::class)
class NotificationWindowRunnerTest {

    private val settingsRepository = mockk<SettingsRepository>()
    private val watchlistRepository = mockk<WatchlistRepository>(relaxed = true)
    private val marketMoversRepository = mockk<MarketMoversRepository>(relaxed = true)
    private val stockRepository = mockk<StockRepository>(relaxed = true)
    private val signalsRepository = mockk<SignalsRepository>(relaxed = true)
    private val notificationQueueProcessor = mockk<NotificationQueueProcessor>(relaxed = true)
    private val diagnosticsRepository = mockk<NotificationDiagnosticsRepository>(relaxed = true)
    private val backgroundRunPolicy = mockk<BackgroundStooqRunPolicy>(relaxed = true)

    private fun buildRunner(): NotificationWindowRunner {
        val context = RuntimeEnvironment.getApplication()
        return NotificationWindowRunner(
            context,
            settingsRepository,
            watchlistRepository,
            marketMoversRepository,
            stockRepository,
            signalsRepository,
            notificationQueueProcessor,
            diagnosticsRepository,
            backgroundRunPolicy
        )
    }

    private fun settings(
        notificationTypes: Set<NotificationType> = setOf(NotificationType.WATCHLIST),
        frequency: NotificationFrequency = NotificationFrequency.THREE_PER_DAY,
        holdingPeriod: HoldingPeriod = HoldingPeriod.MONTHS
    ) = AppSettings(
        frequency = frequency,
        notificationTypes = notificationTypes,
        quietHours = QuietHours(enabled = false, start = "22:00", end = "07:00"),
        scheduleWindows = emptyList<ScheduleWindow>(),
        weeklyDay = DayOfWeek.MONDAY,
        snoozeDuration = SnoozeDurationOption.TWENTY_FOUR_HOURS,
        signalSensitivity = SignalSensitivity(60, 60, -60),
        selectedChartRange = ChartRange.ONE_DAY,
        immediatePostsEnabled = false,
        onboardingCompleted = true,
        holdingPeriod = holdingPeriod
    )

    private fun disabledItem(symbol: String = "AAPL.US") = WatchlistItemEntity(
        symbol = symbol,
        companyName = "Apple",
        exchange = "XNAS",
        addedAt = LocalDateTime.now().minusDays(1),
        alertEnabled = false,
        minScoreForNotify = 60,
        quietHoursStart = null,
        quietHoursEnd = null,
        snoozedUntil = null,
        lastSignalScore = null,
        lastSignalLabel = null,
        lastSignalConfidence = null,
        lastSignalTime = null,
        notes = null,
        sortOrder = 0,
        tags = emptyList(),
        muteMarketMovers = false,
        lastNotifiedAt = null,
        indicatorAlertsJson = null
    )

    private fun snoozedItem() = disabledItem().copy(
        alertEnabled = true,
        snoozedUntil = LocalDateTime.now().plusHours(2)
    )

    private fun eligibleItem() = disabledItem().copy(alertEnabled = true)

    // ============== Early-exit skip paths ==============

    @Test
    fun `no notification sources enabled returns SUCCESS with skipped`() = runTest {
        every { settingsRepository.settingsFlow } returns flowOf(
            settings(notificationTypes = emptySet())
        )
        val result = buildRunner().run("win1")
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
        coVerify { diagnosticsRepository.recordWindowRun("win1", "skipped", any()) }
    }

    @Test
    fun `ONLY_WHEN_OPEN frequency returns SUCCESS with skipped`() = runTest {
        every { settingsRepository.settingsFlow } returns flowOf(
            settings(frequency = NotificationFrequency.ONLY_WHEN_OPEN)
        )
        val result = buildRunner().run("win1")
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
        coVerify { diagnosticsRepository.recordWindowRun("win1", "skipped", any()) }
    }

    @Test
    fun `backgroundRunPolicy skip reason returns SUCCESS with skipped`() = runTest {
        every { settingsRepository.settingsFlow } returns flowOf(settings())
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns "stooq_blocked"
        val result = buildRunner().run("win1")
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
        coVerify { diagnosticsRepository.recordWindowRun("win1", "skipped", "stooq_blocked") }
    }

    // ============== Watchlist item skip paths ==============

    @Test
    fun `watchlist item with alerts disabled is skipped`() = runTest {
        every { settingsRepository.settingsFlow } returns flowOf(settings())
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns listOf(disabledItem())
        coEvery { notificationQueueProcessor.processQueued(any()) } just runs
        val result = buildRunner().run("win1")
        // Should complete successfully without fetching series
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
        coVerify(exactly = 0) { stockRepository.getSeries(any(), any(), any(), any()) }
    }

    @Test
    fun `watchlist item snoozed is skipped`() = runTest {
        every { settingsRepository.settingsFlow } returns flowOf(settings())
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns listOf(snoozedItem())
        coEvery { notificationQueueProcessor.processQueued(any()) } just runs
        val result = buildRunner().run("win1")
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
        coVerify(exactly = 0) { stockRepository.getSeries(any(), any(), any(), any()) }
    }

    // ============== Market movers path (movers-only settings) ==============

    @Test
    fun `market movers enabled with empty movers list completes successfully`() = runTest {
        every { settingsRepository.settingsFlow } returns flowOf(
            settings(notificationTypes = setOf(NotificationType.MARKET_MOVERS))
        )
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns emptyList()
        // Market movers batch returns error → empty movers list
        coEvery { marketMoversRepository.getMarketMoversBatch(any(), any(), any()) } returns
            StooqResult.Error(Exception("network"), "network")
        coEvery { notificationQueueProcessor.processQueued(any()) } just runs
        val result = buildRunner().run("win1")
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
    }

    // ============== Exception handling ==============

    @Test
    fun `unexpected exception in run returns FAILURE`() = runTest {
        every { settingsRepository.settingsFlow } throws RuntimeException("unexpected crash")
        val result = buildRunner().run("win1")
        assertEquals(NotificationWindowRunner.RunOutcome.FAILURE, result)
    }

    // ============== allowAiGeneration flag ==============

    @Test
    fun `allowAiGeneration false skips AI generation in signal computation`() = runTest {
        val now = LocalDateTime.now()
        every { settingsRepository.settingsFlow } returns flowOf(settings())
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns listOf(eligibleItem())
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(
            sampleCandles(now, 25)
        )
        coEvery { stockRepository.getStockOverview(any()) } returns StooqResult.Error(Exception("no overview"), "no overview")
        stubNoDailyHistory()
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), any(), any()) } returns sampleSignal(now)
        coEvery { signalsRepository.isInCooldown(any(), any(), any()) } returns false
        coEvery { signalsRepository.recordEvent(any()) } just runs
        coEvery { notificationQueueProcessor.processCandidates(any(), any()) } just runs

        val result = buildRunner().run("win1", allowAiGeneration = false)
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
        // With allowAiGeneration=false, AI is skipped
        coVerify { signalsRepository.computeSignal(any(), any(), any(), any(), skipAiGeneration = true, bandHistory = any()) }
    }

    // ============== Watchlist + market movers both enabled ==============

    @Test
    fun `both sources enabled processes watchlist and movers`() = runTest {
        every { settingsRepository.settingsFlow } returns flowOf(
            settings(notificationTypes = setOf(NotificationType.WATCHLIST, NotificationType.MARKET_MOVERS))
        )
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns emptyList()
        coEvery { marketMoversRepository.getMarketMoversBatch(any(), any(), any()) } returns
            StooqResult.Error(Exception("network"), "network")
        coEvery { notificationQueueProcessor.processQueued(any()) } just runs
        val result = buildRunner().run("win1")
        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, result)
        // Both paths were attempted
        coVerify { marketMoversRepository.getMarketMoversBatch(any(), any(), any()) }
    }

    // ============== Daily bars for Weeks, Months and Years (answer 11A) ==============

    private fun stubWatchlistRun(now: LocalDateTime, holdingPeriod: HoldingPeriod, item: WatchlistItemEntity = eligibleItem()) {
        every { settingsRepository.settingsFlow } returns flowOf(settings(holdingPeriod = holdingPeriod))
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns listOf(item)
        coEvery { stockRepository.getStockOverview(any()) } returns StooqResult.Error(Exception("no overview"), "no overview")
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), any(), any()) } returns sampleSignal(now)
        coEvery { signalsRepository.isInCooldown(any(), any(), any()) } returns false
        coEvery { signalsRepository.recordEvent(any()) } just runs
        coEvery { notificationQueueProcessor.processCandidates(any(), any()) } just runs
        stubNoDailyHistory()
    }

    /** No cached five-year history and a failing fetch, unless a test says otherwise. */
    private fun stubNoDailyHistory() {
        coEvery { stockRepository.getFreshCachedSeries(any(), any()) } returns StooqResult.Error(Exception("no cache"), "no cache")
        coEvery { stockRepository.getDailyHistory(any(), any()) } returns StooqResult.Error(Exception("blocked"), "blocked")
    }

    private fun dailyCandles(end: LocalDateTime, days: Int) =
        (days downTo 0).map { k -> PriceCandle(end.minusDays(k.toLong()), 100.0, 101.0, 99.0, 100.0 + k % 3, 1_000L) }

    /** About five years of daily bars ending yesterday: what getDailyHistory returns. */
    private fun fiveYears(now: LocalDateTime) = dailyCandles(now.minusDays(1), 1900)

    @Test
    fun `months scores six months of the five-year daily history, with that history's band`() = runTest {
        val now = LocalDateTime.now()
        stubWatchlistRun(now, HoldingPeriod.MONTHS)
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(sampleCandles(now, 25))
        coEvery { stockRepository.getDailyHistory("AAPL.US", any()) } returns StooqResult.Success(fiveYears(now))

        assertEquals(NotificationWindowRunner.RunOutcome.SUCCESS, buildRunner().run("win1"))

        coVerify { stockRepository.getDailyHistory("AAPL.US", any()) }
        coVerify(exactly = 0) { stockRepository.getDailySeriesFallback(any(), any()) }
        coVerify {
            signalsRepository.computeSignal(
                "AAPL.US",
                match { RuleBasedSignalModel.isDailyBars(it) && it.size in 170..190 },
                ChartRange.SIX_MONTH,
                any(),
                any(),
                match { it?.size == 1901 }
            )
        }
    }

    @Test
    fun `a cached five-year history is used without a request`() = runTest {
        val now = LocalDateTime.now()
        stubWatchlistRun(now, HoldingPeriod.MONTHS)
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(sampleCandles(now, 25))
        coEvery { stockRepository.getFreshCachedSeries("AAPL.US", ChartRange.FIVE_YEAR) } returns
            StooqResult.Success(fiveYears(now))

        buildRunner().run("win1")

        coVerify(exactly = 0) { stockRepository.getDailyHistory(any(), any()) }
        coVerify {
            signalsRepository.computeSignal("AAPL.US", any(), ChartRange.SIX_MONTH, any(), any(), match { it?.size == 1901 })
        }
    }

    @Test
    fun `a five-year daily series is its own band history`() = runTest {
        val now = LocalDateTime.now()
        stubWatchlistRun(now, HoldingPeriod.MONTHS)
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns
            StooqResult.Success(dailyCandles(now.minusMinutes(1), 1900))

        buildRunner().run("win1")

        coVerify(exactly = 0) { stockRepository.getFreshCachedSeries(any(), ChartRange.FIVE_YEAR) }
        coVerify(exactly = 0) { stockRepository.getDailyHistory(any(), any()) }
        coVerify {
            signalsRepository.computeSignal("AAPL.US", match { it.size in 170..190 }, ChartRange.SIX_MONTH, any(), any(), match { it?.size == 1901 })
        }
    }

    @Test
    fun `without a history, daily bars that cover the window are cut and scored alone`() = runTest {
        val now = LocalDateTime.now()
        stubWatchlistRun(now, HoldingPeriod.MONTHS)
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns
            StooqResult.Success(dailyCandles(now.minusMinutes(1), 300))

        buildRunner().run("win1")

        coVerify(exactly = 0) { stockRepository.getDailySeriesFallback(any(), any()) }
        coVerify {
            signalsRepository.computeSignal("AAPL.US", match { it.size in 170..190 }, ChartRange.SIX_MONTH, any(), any(), null)
        }
    }

    @Test
    fun `a failed daily fetch scores the fetched series`() = runTest {
        val now = LocalDateTime.now()
        val intraday = sampleCandles(now, 25)
        stubWatchlistRun(now, HoldingPeriod.YEARS)
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(intraday)

        buildRunner().run("win1")

        coVerify { stockRepository.getDailyHistory("AAPL.US", any()) }
        coVerify { signalsRepository.computeSignal("AAPL.US", intraday, ChartRange.ONE_DAY, any(), any(), null) }
    }

    @Test
    fun `hours keeps scoring the intraday series`() = runTest {
        val now = LocalDateTime.now()
        val intraday = sampleCandles(now, 25)
        stubWatchlistRun(now, HoldingPeriod.HOURS)
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(intraday)

        buildRunner().run("win1")

        coVerify(exactly = 0) { stockRepository.getDailySeriesFallback(any(), any()) }
        coVerify(exactly = 0) { stockRepository.getDailyHistory(any(), any()) }
        coVerify { signalsRepository.computeSignal("AAPL.US", intraday, ChartRange.ONE_DAY, any(), any(), null) }
    }

    @Test
    fun `indicator-alert events carry the score from the item's daily bars`() = runTest {
        val now = LocalDateTime.now()
        val alerts = IndicatorAlertJson.toJson(
            listOf(IndicatorAlertSetting(IndicatorMetric.RSI_14, 30.0, AlertDirection.BELOW, enabled = true))
        )
        stubWatchlistRun(now, HoldingPeriod.MONTHS, eligibleItem().copy(indicatorAlertsJson = alerts))
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(sampleCandles(now, 25))
        coEvery { stockRepository.getDailyHistory("AAPL.US", any()) } returns StooqResult.Success(fiveYears(now))

        buildRunner().run("win1")

        coVerify(exactly = 2) {
            signalsRepository.computeSignal("AAPL.US", any(), ChartRange.SIX_MONTH, any(), any(), match { it?.size == 1901 })
        }
    }

    @Test
    fun `market movers score daily bars for months`() = runTest {
        val now = LocalDateTime.now()
        every { settingsRepository.settingsFlow } returns flowOf(settings(setOf(NotificationType.MARKET_MOVERS)))
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns emptyList()
        val mover = MarketMoverItem("NVDA.US", "Nvidia", null, 100.0, 5.0, 1, null, null)
        coEvery { marketMoversRepository.getMarketMoversBatch(any(), any(), any()) } returns StooqResult.Success(
            MarketMoversRepository.BatchSnapshots(
                snapshots = mapOf(MarketMoverDirection.INCREASERS to MarketMoversSnapshot(listOf(mover), now, false, false)),
                liveErrorMessage = null,
                liveException = null
            )
        )
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(sampleCandles(now, 25))
        stubNoDailyHistory()
        coEvery { stockRepository.getDailyHistory("NVDA.US", any()) } returns StooqResult.Success(fiveYears(now))
        coEvery { stockRepository.getStockOverview(any()) } returns StooqResult.Error(Exception("no overview"), "no overview")
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), any(), any()) } returns sampleSignal(now)

        buildRunner().run("win1")

        coVerify {
            signalsRepository.computeSignal(
                "NVDA.US", match { RuleBasedSignalModel.isDailyBars(it) }, ChartRange.SIX_MONTH, any(), any(), match { it?.size == 1901 }
            )
        }
    }

    @Test
    fun `a failed AI score retries without AI, keeping the band history`() = runTest {
        val now = LocalDateTime.now()
        stubWatchlistRun(now, HoldingPeriod.MONTHS)
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(sampleCandles(now, 25))
        coEvery { stockRepository.getDailyHistory("AAPL.US", any()) } returns StooqResult.Success(fiveYears(now))
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), false, any()) } throws IllegalStateException("gemma")

        buildRunner().run("win1")

        coVerify {
            signalsRepository.computeSignal("AAPL.US", any(), ChartRange.SIX_MONTH, any(), true, match { it?.size == 1901 })
        }
    }

    @Test
    fun `indicator alerts on hours score the fetched series with no band history`() = runTest {
        val now = LocalDateTime.now()
        val intraday = sampleCandles(now, 25)
        val alerts = IndicatorAlertJson.toJson(
            listOf(IndicatorAlertSetting(IndicatorMetric.RSI_14, 30.0, AlertDirection.BELOW, enabled = true))
        )
        stubWatchlistRun(now, HoldingPeriod.HOURS, eligibleItem().copy(indicatorAlertsJson = alerts))
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(intraday)

        buildRunner().run("win1")

        coVerify { signalsRepository.computeSignal("AAPL.US", intraday, ChartRange.ONE_DAY, any(), any(), null) }
        // The alert's attached score uses the alert's own series (1 month on Hours), still with no band history.
        coVerify { signalsRepository.computeSignal("AAPL.US", any(), ChartRange.ONE_MONTH, any(), any(), null) }
    }

    @Test
    fun `indicator alerts on months in a run without AI never start Gemma`() = runTest {
        assertAlertsSkipAi(HoldingPeriod.MONTHS)
    }

    @Test
    fun `indicator alerts on hours in a run without AI never start Gemma`() = runTest {
        assertAlertsSkipAi(HoldingPeriod.HOURS)
    }

    /** The main score and the alert's attached score both ask for cached AI scores only. */
    private suspend fun assertAlertsSkipAi(period: HoldingPeriod) {
        val now = LocalDateTime.now()
        val alerts = IndicatorAlertJson.toJson(
            listOf(IndicatorAlertSetting(IndicatorMetric.RSI_14, 30.0, AlertDirection.BELOW, enabled = true))
        )
        stubWatchlistRun(now, period, eligibleItem().copy(indicatorAlertsJson = alerts))
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(sampleCandles(now, 25))
        coEvery { stockRepository.getDailyHistory("AAPL.US", any()) } returns StooqResult.Success(fiveYears(now))

        buildRunner().run("win1", allowAiGeneration = false)

        coVerify(exactly = 2) { signalsRepository.computeSignal("AAPL.US", any(), any(), any(), true, any()) }
        coVerify(exactly = 0) { signalsRepository.computeSignal(any(), any(), any(), any(), false, any()) }
    }

    private fun stubMoversRun(now: LocalDateTime, holdingPeriod: HoldingPeriod) {
        every { settingsRepository.settingsFlow } returns flowOf(
            settings(setOf(NotificationType.MARKET_MOVERS), holdingPeriod = holdingPeriod)
        )
        every { backgroundRunPolicy.windowSkipReason(any(), any()) } returns null
        coEvery { watchlistRepository.getAll() } returns emptyList()
        val mover = MarketMoverItem("NVDA.US", "Nvidia", null, 100.0, 5.0, 1, null, null)
        coEvery { marketMoversRepository.getMarketMoversBatch(any(), any(), any()) } returns StooqResult.Success(
            MarketMoversRepository.BatchSnapshots(
                snapshots = mapOf(MarketMoverDirection.INCREASERS to MarketMoversSnapshot(listOf(mover), now, false, false)),
                liveErrorMessage = null,
                liveException = null
            )
        )
        coEvery { stockRepository.getSeries(any(), any(), any(), any()) } returns StooqResult.Success(sampleCandles(now, 25))
        stubNoDailyHistory()
        coEvery { stockRepository.getDailyHistory("NVDA.US", any()) } returns StooqResult.Success(fiveYears(now))
        coEvery { stockRepository.getStockOverview(any()) } returns StooqResult.Error(Exception("no overview"), "no overview")
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), any(), any()) } returns sampleSignal(now)
    }

    @Test
    fun `market movers on hours score their own bars with no band history`() = runTest {
        val now = LocalDateTime.now()
        stubMoversRun(now, HoldingPeriod.HOURS)

        buildRunner().run("win1")

        coVerify(exactly = 0) { stockRepository.getDailyHistory(any(), any()) }
        coVerify { signalsRepository.computeSignal("NVDA.US", match { it.size == 25 }, any(), any(), any(), null) }
    }

    @Test
    fun `market movers without AI keep the band history`() = runTest {
        val now = LocalDateTime.now()
        stubMoversRun(now, HoldingPeriod.MONTHS)

        buildRunner().run("win1", allowAiGeneration = false)

        coVerify {
            signalsRepository.computeSignal("NVDA.US", any(), ChartRange.SIX_MONTH, any(), true, match { it?.size == 1901 })
        }
    }

    @Test
    fun `a market mover's failed AI score retries without AI, keeping the band history`() = runTest {
        val now = LocalDateTime.now()
        stubMoversRun(now, HoldingPeriod.MONTHS)
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), false, any()) } throws IllegalStateException("gemma")

        buildRunner().run("win1")

        coVerify {
            signalsRepository.computeSignal("NVDA.US", any(), ChartRange.SIX_MONTH, any(), true, match { it?.size == 1901 })
        }
    }

    // ============== Helpers ==============

    private fun sampleCandles(now: LocalDateTime, count: Int) =
        (0 until count).map { i ->
            PriceCandle(
                time = now.minusMinutes((count - i) * 5L),
                open = 100.0 + i, high = 105.0 + i, low = 99.0 + i,
                close = 104.0 + i, volume = 1_000L + i
            )
        }

    private fun sampleSignal(now: LocalDateTime, score: Int = 80) = SignalResult(
        score = score, averageScore = score, modeScore = score, confidence = 85,
        aiScore = null, aiConfidence = null, aiSummary = null,
        aiReasons = emptyList(), reasons = emptyList(),
        modelScores = emptyMap(), generatedAt = now
    )
}
