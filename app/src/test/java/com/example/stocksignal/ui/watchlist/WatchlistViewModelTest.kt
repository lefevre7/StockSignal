package com.example.stocksignal.ui.watchlist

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
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.settings.SignalSensitivity
import com.example.stocksignal.data.settings.SnoozeDurationOption
import com.example.stocksignal.data.stooq.model.Result
import com.example.stocksignal.data.stooq.network.StooqRequestBlocker
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.StockOverview
import com.example.stocksignal.domain.signal.RuleBasedSignalModel
import com.example.stocksignal.notifications.NotificationDiagnosticsRepository
import com.example.stocksignal.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDateTime

/** Which bars the watchlist cards score (answer 11A), and their unusual-move chip. */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchlistViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val watchlistRepository = mockk<WatchlistRepository>(relaxed = true)
    private val stockRepository = mockk<StockRepository>()
    private val signalsRepository = mockk<SignalsRepository>()
    private val settingsRepository = mockk<SettingsRepository>()
    private val diagnosticsRepository = mockk<NotificationDiagnosticsRepository>(relaxed = true)
    private val stooqRequestBlocker = mockk<StooqRequestBlocker>(relaxed = true)

    private val symbol = "AMD.US"
    private val now = LocalDateTime.now()
    private val intraday = (0 until 30).map { i ->
        PriceCandle(now.minusMinutes(10L * (30 - i)), 100.0, 101.0, 99.0, 100.0 + i % 3, 1_000L)
    }
    private val daily = (2000 downTo 1).map { k ->
        PriceCandle(now.toLocalDate().minusDays(k.toLong()).atStartOfDay(), 100.0, 101.0, 99.0, 100.0 + k % 5, 1_000L)
    }

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>(), any<Throwable>()) } returns 0
        every { watchlistRepository.watchlistFlow } returns MutableStateFlow(listOf(entity()))
        every { diagnosticsRepository.stooqBlockedFlow() } returns flowOf(NotificationDiagnosticsRepository.StooqBlockedInfo(null, null, null))
        coEvery { stockRepository.getFreshCachedSeries(any(), any()) } returns Result.Error(Exception("none"), "none")
        coEvery { stockRepository.getStockOverview(any()) } returns Result.Error(Exception("none"), "none")
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), any(), any()) } returns null
        coEvery { stockRepository.getDailyHistory(any(), any()) } returns Result.Error(Exception("none"), "none")
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun settings(period: HoldingPeriod) = AppSettings(
        frequency = NotificationFrequency.THREE_PER_DAY,
        notificationTypes = setOf(NotificationType.WATCHLIST),
        quietHours = QuietHours(enabled = false, start = "22:00", end = "07:00"),
        scheduleWindows = emptyList(),
        weeklyDay = DayOfWeek.MONDAY,
        snoozeDuration = SnoozeDurationOption.TWENTY_FOUR_HOURS,
        signalSensitivity = SignalSensitivity(60, 60, -60),
        selectedChartRange = ChartRange.ONE_DAY,
        immediatePostsEnabled = false,
        onboardingCompleted = true,
        holdingPeriod = period
    )

    private fun entity() = WatchlistItemEntity(
        symbol = symbol, companyName = "AMD", exchange = "XNAS", addedAt = now.minusDays(1), alertEnabled = true,
        minScoreForNotify = 60, quietHoursStart = null, quietHoursEnd = null, snoozedUntil = null,
        lastSignalScore = null, lastSignalLabel = null, lastSignalConfidence = null, lastSignalTime = null,
        notes = null, sortOrder = 0, tags = emptyList(), muteMarketMovers = false, lastNotifiedAt = null,
        indicatorAlertsJson = null
    )

    private fun start(period: HoldingPeriod): WatchlistViewModel {
        every { settingsRepository.settingsFlow } returns MutableStateFlow(settings(period))
        return WatchlistViewModel(
            watchlistRepository, stockRepository, signalsRepository, settingsRepository,
            diagnosticsRepository, stooqRequestBlocker
        )
    }

    @Test
    fun `months cards score six months of the five-year daily history`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday)
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Success(daily)
        start(HoldingPeriod.MONTHS)
        advanceUntilIdle()
        coVerify {
            signalsRepository.computeSignal(
                symbol, match { RuleBasedSignalModel.isDailyBars(it) && it.size in 170..190 }, ChartRange.SIX_MONTH, any(), false,
                daily
            )
        }
        coVerify(exactly = 0) { stockRepository.getDailySeriesFallback(any(), any(), any()) }
    }

    @Test
    fun `years cards score five years of daily bars`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday)
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Success(daily)
        start(HoldingPeriod.YEARS)
        advanceUntilIdle()
        coVerify {
            signalsRepository.computeSignal(symbol, match { it.size in 1820..1830 }, ChartRange.FIVE_YEAR, any(), false, daily)
        }
    }

    @Test
    fun `hours cards keep scoring today's intraday bars`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday)
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Success(daily)
        start(HoldingPeriod.HOURS)
        advanceUntilIdle()
        coVerify { signalsRepository.computeSignal(symbol, intraday, ChartRange.ONE_DAY, any(), false, daily) }
        coVerify(exactly = 0) { stockRepository.getDailySeriesFallback(any(), any(), any()) }
    }

    @Test
    fun `a short intraday day borrows the daily history once`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday.take(5))
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Success(daily)
        start(HoldingPeriod.WEEKS)
        advanceUntilIdle()
        coVerify(exactly = 1) { stockRepository.getDailyHistory(symbol, any()) }
        coVerify { signalsRepository.computeSignal(symbol, match { it.size in 170..190 }, ChartRange.SIX_MONTH, any(), false, daily) }
    }

    @Test
    fun `without daily bars the card scores the intraday bars`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday)
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Error(Exception("blocked"), "blocked")
        start(HoldingPeriod.MONTHS)
        advanceUntilIdle()
        coVerify { signalsRepository.computeSignal(symbol, intraday, ChartRange.ONE_DAY, any(), false) }
    }

    // --------------------------------------------------------------------------- first paint from the caches

    @Test
    fun `cards show from the caches before any request, the score waiting for daily bars`() = runTest(mainDispatcherRule.dispatcher) {
        val live = CompletableDeferred<Result<List<PriceCandle>>>()
        coEvery { stockRepository.getFreshCachedSeries(symbol, ChartRange.ONE_DAY) } returns Result.Success(intraday)
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } coAnswers { live.await() }
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Success(daily)

        val vm = start(HoldingPeriod.MONTHS)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.watchlistCards.collect {} }
        advanceUntilIdle()
        val painted = vm.watchlistCards.value.single()
        assertEquals(intraday.last().close, painted.price!!, 0.0)
        assertTrue("Months waits for the daily bars instead of scoring the intraday bars", painted.scorePending)
        assertNull(painted.signal)
        coVerify(exactly = 0) { signalsRepository.computeSignal(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { stockRepository.getStockOverview(any()) }

        live.complete(Result.Success(intraday))
        advanceUntilIdle()
        assertFalse(vm.watchlistCards.value.single().scorePending)
        coVerify(exactly = 1) {
            signalsRepository.computeSignal(symbol, match { it.size in 170..190 }, ChartRange.SIX_MONTH, any(), false, daily)
        }
    }

    @Test
    fun `a cached daily history scores the first paint without Gemma or a request`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getFreshCachedSeries(symbol, ChartRange.ONE_DAY) } returns Result.Success(intraday)
        coEvery { stockRepository.getFreshCachedSeries(symbol, ChartRange.FIVE_YEAR) } returns Result.Success(daily)
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } coAnswers {
            CompletableDeferred<Result<List<PriceCandle>>>().await()
        }

        start(HoldingPeriod.MONTHS)
        advanceUntilIdle()
        coVerify(exactly = 1) {
            signalsRepository.computeSignal(symbol, match { it.size in 170..190 }, ChartRange.SIX_MONTH, null, true, daily)
        }
        coVerify(exactly = 0) { stockRepository.getDailyHistory(any(), any()) }
        coVerify(exactly = 0) { stockRepository.getStockOverview(any()) }
    }

    @Test
    fun `a card waiting for daily bars scores its cached bars when every request fails`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getFreshCachedSeries(symbol, ChartRange.ONE_DAY) } returns Result.Success(intraday)
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns
            Result.Error(Exception("blocked"), "blocked")
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Error(Exception("blocked"), "blocked")

        val card = cards(HoldingPeriod.MONTHS).single()

        assertFalse("the card no longer waits on 'Scoring…'", card.scorePending)
        coVerify(exactly = 1) {
            signalsRepository.computeSignal(symbol, intraday, ChartRange.ONE_DAY, null, true, null)
        }
        coVerify(exactly = 0) { stockRepository.getStockOverview(any()) }
    }

    @Test
    fun `an unexpected error on the live pass also ends 'Scoring…'`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getFreshCachedSeries(symbol, ChartRange.ONE_DAY) } returns Result.Success(intraday)
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } throws IllegalStateException("boom")

        assertFalse(cards(HoldingPeriod.MONTHS).single().scorePending)
    }

    @Test
    fun `a failure while painting from the cache still fetches live data`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getFreshCachedSeries(symbol, ChartRange.ONE_DAY) } returns Result.Success(intraday)
        coEvery { signalsRepository.computeSignal(any(), any(), any(), any(), true, any()) } throws IllegalStateException("cache")
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday)

        start(HoldingPeriod.HOURS)
        advanceUntilIdle()
        coVerify { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) }
        coVerify { signalsRepository.computeSignal(symbol, intraday, ChartRange.ONE_DAY, any(), false, any()) }
    }

    @Test
    fun `a card shows before any data arrives, with nothing pending`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } coAnswers {
            CompletableDeferred<Result<List<PriceCandle>>>().await()
        }
        val card = cards(HoldingPeriod.MONTHS).single()
        assertNull(card.price)
        assertNull(card.unusualMove)
        assertFalse(card.scorePending)
    }

    @Test
    fun `a second refresh within ten minutes reuses the cards`() = runTest(mainDispatcherRule.dispatcher) {
        val list = MutableStateFlow(listOf(entity()))
        every { watchlistRepository.watchlistFlow } returns list
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday)
        start(HoldingPeriod.HOURS)
        advanceUntilIdle()
        list.value = listOf(entity().copy(notes = "edited"))
        advanceUntilIdle()
        coVerify(exactly = 1) { stockRepository.getFreshCachedSeries(symbol, ChartRange.ONE_DAY) }
        coVerify(exactly = 1) { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) }
    }

    @Test
    fun `the live pass hands the overview to the AI score`() = runTest(mainDispatcherRule.dispatcher) {
        val overview = StockOverview(symbol = symbol, peRatio = 20.0)
        coEvery { stockRepository.getStockOverview(symbol) } returns Result.Success(overview)
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns Result.Success(intraday)
        start(HoldingPeriod.HOURS)
        advanceUntilIdle()
        coVerify { signalsRepository.computeSignal(symbol, intraday, ChartRange.ONE_DAY, overview, false, null) }
    }

    // --------------------------------------------------------------------------- unusual-move chip

    private fun quietDaily(days: Int = 300): List<PriceCandle> = (days downTo 1).map { k ->
        val c = 100.0 * kotlin.math.exp(0.01 * kotlin.math.sin(k * 0.7))
        PriceCandle(now.toLocalDate().minusDays(k.toLong()).atStartOfDay(), c, c, c, c, 1_000L)
    }

    /** Today's 10-minute bars, all at 100 except the last. */
    private fun todayEndingAt(last: Double): List<PriceCandle> = (0 until 30).map { i ->
        val c = if (i == 29) last else 100.0
        PriceCandle(now.toLocalDate().atTime(7, 0).plusMinutes(10L * i), c, c, c, c, 1_000L)
    }

    private suspend fun TestScope.cards(period: HoldingPeriod): List<WatchlistCardState> {
        val vm = start(period)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.watchlistCards.collect {} }
        advanceUntilIdle()
        return vm.watchlistCards.value
    }

    @Test
    fun `a big jump today puts the unusual-move chip on the card`() = runTest(mainDispatcherRule.dispatcher) {
        val history = quietDaily()
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns
            Result.Success(todayEndingAt(history.last().close * 1.10))
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Success(history)
        val move = requireNotNull(cards(HoldingPeriod.HOURS).single().unusualMove)
        assertEquals(10.0, move.changePercent, 1e-9)
        assertTrue(move.multiple >= 3.0)
    }

    @Test
    fun `an ordinary day shows no chip`() = runTest(mainDispatcherRule.dispatcher) {
        val history = quietDaily()
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns
            Result.Success(todayEndingAt(history.last().close * 1.001))
        coEvery { stockRepository.getDailyHistory(symbol, any()) } returns Result.Success(history)
        assertNull(cards(HoldingPeriod.MONTHS).single().unusualMove)
    }

    @Test
    fun `no daily history means no chip`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { stockRepository.getSeries(symbol, ChartRange.ONE_DAY, true, null) } returns
            Result.Success(todayEndingAt(150.0))
        assertNull(cards(HoldingPeriod.MONTHS).single().unusualMove)
    }
}
