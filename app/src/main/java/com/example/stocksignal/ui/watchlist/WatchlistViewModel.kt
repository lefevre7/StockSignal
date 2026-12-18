package com.example.stocksignal.ui.watchlist

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.stocksignal.data.local.entity.WatchlistItemEntity
import com.example.stocksignal.data.local.repository.WatchlistRepository
import com.example.stocksignal.data.repository.SignalsRepository
import com.example.stocksignal.data.repository.StockRepository
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.domain.signal.RangeBandCalculator
import com.example.stocksignal.domain.signal.ScoringBars
import com.example.stocksignal.domain.signal.UnusualMove
import com.example.stocksignal.data.stooq.model.Result
import com.example.stocksignal.data.stooq.network.StooqRequestBlocker
import com.example.stocksignal.domain.model.AlertSettings
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.IndicatorAlertJson
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.SignalResult
import com.example.stocksignal.domain.model.SignalSnapshot
import com.example.stocksignal.domain.model.WatchlistItem
import com.example.stocksignal.notifications.NotificationDiagnosticsRepository
import com.example.stocksignal.ui.model.AiGenerationState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import java.time.Duration
import java.time.LocalDateTime
import javax.inject.Inject

@HiltViewModel
class WatchlistViewModel @Inject constructor(
    private val watchlistRepository: WatchlistRepository,
    private val stockRepository: StockRepository,
    private val signalsRepository: SignalsRepository,
    private val settingsRepository: SettingsRepository,
    private val diagnosticsRepository: NotificationDiagnosticsRepository,
    private val stooqRequestBlocker: StooqRequestBlocker
) : ViewModel() {

    private val marketData = MutableStateFlow<Map<String, WatchlistMarketData>>(emptyMap())
    private val _errorMessage = MutableStateFlow<String?>(null)

    val stooqBlockedMessage: StateFlow<String?> = diagnosticsRepository.stooqBlockedFlow()
        .map { info ->
            val message = info.message?.takeIf { it.isNotBlank() }
            val until = info.blockedUntilMillis
            if (message == null) return@map null
            if (until != null && until <= System.currentTimeMillis()) return@map null
            message
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val watchlistCards: StateFlow<List<WatchlistCardState>> = combine(
        watchlistRepository.watchlistFlow,
        marketData
    ) { entities, data ->
        entities.map { entity ->
            val item = entity.toDomain()
            val market = data[item.symbol]
            WatchlistCardState(
                item = item,
                series = market?.series.orEmpty(),
                signal = market?.signal,
                price = market?.price,
                percentChange = market?.percentChange,
                updatedAt = market?.updatedAt,
                unusualMove = market?.unusualMove,
                scorePending = market?.scorePending ?: false
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val errorMessage: StateFlow<String?> = _errorMessage

    init {
        viewModelScope.launch {
            watchlistRepository.watchlistFlow.collect { items ->
                try {
                    refreshMarketData(items)
                    _errorMessage.value = null
                } catch (e: Exception) {
                    Log.e(TAG, "Error refreshing market data", e)
                    _errorMessage.value = "Failed to refresh market data: ${e.message}"
                }
            }
        }
    }

    fun persistCustomOrder(items: List<WatchlistItem>) {
        viewModelScope.launch {
            try {
                watchlistRepository.updateSortOrder(items.map { it.symbol })
            } catch (e: Exception) {
                Log.e(TAG, "Error persisting custom order", e)
                _errorMessage.value = "Failed to save order: ${e.message}"
            }
        }
    }

    fun remove(symbol: String) {
        viewModelScope.launch {
            try {
                watchlistRepository.deleteBySymbol(symbol)
            } catch (e: Exception) {
                Log.e(TAG, "Error removing symbol: $symbol", e)
                _errorMessage.value = "Failed to remove $symbol: ${e.message}"
            }
        }
    }

    fun snooze(symbol: String) {
        viewModelScope.launch {
            try {
                val item = watchlistRepository.getBySymbol(symbol) ?: return@launch
                val settings = settingsRepository.settingsFlow.first()
                val duration = Duration.ofMinutes(settings.snoozeDuration.minutes)
                val until = LocalDateTime.now().plus(duration)
                watchlistRepository.upsert(item.copy(snoozedUntil = until))
            } catch (e: Exception) {
                Log.e(TAG, "Error snoozing symbol: $symbol", e)
                _errorMessage.value = "Failed to snooze $symbol: ${e.message}"
            }
        }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun clearStooqBlock() {
        viewModelScope.launch {
            stooqRequestBlocker.clearBlock()
            diagnosticsRepository.clearStooqBlocked()
        }
    }

    private suspend fun refreshMarketData(items: List<WatchlistItemEntity>) = coroutineScope {
        val symbols = items.map { it.symbol }.toSet()
        // First every new card from the caches, with no network request and no Gemma run, so the whole list
        // shows at once; then each stock's live prices and daily history, one stock at a time.
        val paintedFromCache = symbols.filter { paintFromCache(it) }.toSet()
        for (symbol in symbols) {
            fetchMarketData(symbol, refreshAfterCache = symbol in paintedFromCache)
        }
        marketData.update { current ->
            current.filterKeys { it in symbols }
        }
    }

    /**
     * Shows a card that has no data yet from today's cached intraday series and the cached daily history,
     * without a network request or a Gemma run. Returns true when it did.
     */
    private suspend fun paintFromCache(symbol: String): Boolean {
        if (marketData.value[symbol] != null) return false
        return try {
            val cached = stockRepository.getFreshCachedSeries(symbol, ChartRange.ONE_DAY) as? Result.Success
                ?: return false
            val history = (stockRepository.getFreshCachedSeries(symbol, ChartRange.FIVE_YEAR) as? Result.Success)?.data
            updateMarketData(symbol, cached.data, history, ChartRange.ONE_DAY, cacheOnly = true)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error showing cached data for $symbol", e)
            false
        }
    }

    private suspend fun fetchMarketData(symbol: String, refreshAfterCache: Boolean) {
        try {
            val existing = marketData.value[symbol]
            if (existing != null && !isStale(existing) && !refreshAfterCache) return

            when (val result = stockRepository.getSeries(symbol, ChartRange.ONE_DAY, forceRefresh = true, eventType = null)) {
                is Result.Success -> {
                    // Short intraday series (under 20 bars) show and score the daily history's last 6 months.
                    if (result.data.size < MIN_CANDLES_FOR_SIGNAL) {
                        Log.d(TAG, "Insufficient intraday candles for $symbol (${result.data.size}), falling back to daily")
                    }
                    updateMarketData(symbol, result.data, dailyHistoryOrEmpty(symbol), ChartRange.ONE_DAY)
                }
                is Result.Error -> {
                    Log.w(TAG, "Error fetching market data for $symbol: ${result.message}")
                    when (val fallback = stockRepository.getDailyHistory(symbol)) {
                        is Result.Success -> updateMarketData(symbol, emptyList(), fallback.data, ChartRange.ONE_DAY)
                        is Result.Error -> {
                            Log.e(TAG, "Fallback also failed for $symbol", fallback.exception)
                            scoreWithoutDailyHistory(symbol)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error fetching market data for $symbol", e)
            scoreWithoutDailyHistory(symbol)
        }
    }

    /**
     * When the live pass couldn't get any data, a card painted from the caches that still waits for its daily bars
     * ("Scoring…") scores its cached bars instead, with no request and no Gemma run, as the stock detail screen does
     * when its daily history fails. Otherwise the card would wait until the next successful refresh.
     */
    private suspend fun scoreWithoutDailyHistory(symbol: String) {
        val pending = marketData.value[symbol]?.takeIf { it.scorePending } ?: return
        try {
            updateMarketData(symbol, pending.series, emptyList(), ChartRange.ONE_DAY, cacheOnly = true)
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error scoring cached data for $symbol", e)
        }
    }

    /**
     * [dailyHistory] is the stock's five years of daily bars (the 24-hour cache the stock detail screen
     * shares); null means not loaded yet, an empty list that it couldn't be had. It gives the band behind the
     * unusual-move chip and the big-move rule, the Weeks/Months/Years scoring bars (answer 11A), and, cut to its
     * last 6 months, the card's chart and bars when today's intraday series is too short. Until it is loaded a
     * Weeks/Months/Years card shows "Scoring…" rather than scoring the intraday bars and changing a moment later
     * (only a new card is painted without it, from the caches). [cacheOnly] skips the network (overview) and
     * Gemma generation.
     */
    private suspend fun updateMarketData(
        symbol: String,
        intradaySeries: List<PriceCandle>,
        dailyHistory: List<PriceCandle>?,
        range: ChartRange,
        cacheOnly: Boolean = false
    ) {
        val history = dailyHistory.orEmpty()
        val dailySeries = ScoringBars.lastMonths(history, FALLBACK_MONTHS)
        // Use intraday for display (price, chart) if available, otherwise daily
        val displaySeries = intradaySeries.ifEmpty { dailySeries }
        if (displaySeries.isEmpty()) return
        
        // Use daily series for signal computation if we have it and intraday is insufficient
        val signalSeries = if (dailySeries.isNotEmpty() && intradaySeries.size < MIN_CANDLES_FOR_SIGNAL) {
            dailySeries
        } else {
            intradaySeries.ifEmpty { dailySeries }
        }
        
        // Weeks, Months and Years score daily bars whatever the card shows (answer 11A).
        val holdingPeriod = settingsRepository.settingsFlow.first().holdingPeriod
        val waitingForDaily = ScoringBars.usesDailyBars(holdingPeriod) && dailyHistory == null
        val signal = if (waitingForDaily) {
            null
        } else {
            val scoringSeries = if (ScoringBars.usesDailyBars(holdingPeriod)) {
                ScoringBars.select(holdingPeriod, signalSeries, history)
            } else {
                signalSeries
            }
            val scoringRange = if (scoringSeries === signalSeries) range else ScoringBars.scoringRange(holdingPeriod, range)
            Log.d(TAG, "$symbol: display=${displaySeries.size}, signal=${scoringSeries.size} candles")
            val overview = if (cacheOnly) {
                null
            } else {
                when (val overviewResult = stockRepository.getStockOverview(symbol)) {
                    is Result.Success -> overviewResult.data
                    is Result.Error -> null
                }
            }
            // The live pass may run Gemma (skipAiGeneration = false); the cache pass only reads cached AI scores.
            signalsRepository.computeSignal(
                symbol,
                scoringSeries,
                scoringRange,
                overview,
                skipAiGeneration = cacheOnly,
                bandHistory = history.ifEmpty { null }
            )
        }
        
        val price = displaySeries.lastOrNull()?.close
        val prev = displaySeries.getOrNull(displaySeries.lastIndex - 1)
        val percentChange = when {
            price != null && prev != null && prev.close != 0.0 ->
                ((price - prev.close) / prev.close) * 100.0
            price != null && displaySeries.lastOrNull()?.open != null && displaySeries.last().open != 0.0 ->
                ((price - displaySeries.last().open) / displaySeries.last().open) * 100.0
            else -> null
        }
        val latest = listOfNotNull(displaySeries.lastOrNull(), history.lastOrNull()).maxByOrNull { it.time }
        val updated = WatchlistMarketData(
            series = displaySeries,
            signal = signal,
            price = price,
            percentChange = percentChange,
            updatedAt = LocalDateTime.now(),
            unusualMove = RangeBandCalculator.latestUnusualMove(history, latest),
            scorePending = waitingForDaily
        )
        marketData.update { current -> current + (symbol to updated) }
    }

    /** Five years of daily bars from the 24-hour cache (at most one request per stock per day), or none. */
    private suspend fun dailyHistoryOrEmpty(symbol: String): List<PriceCandle> =
        (stockRepository.getDailyHistory(symbol) as? Result.Success)?.data.orEmpty()

    private fun isStale(data: WatchlistMarketData): Boolean {
        return Duration.between(data.updatedAt, LocalDateTime.now()) > Duration.ofMinutes(10)
    }

    companion object {
        private const val TAG = "WatchlistViewModel"
        private const val MIN_CANDLES_FOR_SIGNAL = 20
        private const val FALLBACK_MONTHS = 6L
    }
}

data class WatchlistCardState(
    val item: WatchlistItem,
    val series: List<PriceCandle>,
    val signal: SignalResult?,
    val price: Double?,
    val percentChange: Double?,
    val updatedAt: LocalDateTime?,
    val aiGenerationState: AiGenerationState = AiGenerationState.IDLE,
    val unusualMove: UnusualMove? = null,
    /** True while a Weeks/Months/Years score waits for the stock's daily bars; the card shows "Scoring…". */
    val scorePending: Boolean = false
)

private data class WatchlistMarketData(
    val series: List<PriceCandle>,
    val signal: SignalResult?,
    val price: Double?,
    val percentChange: Double?,
    val updatedAt: LocalDateTime,
    val unusualMove: UnusualMove? = null,
    val scorePending: Boolean
)

private fun WatchlistItemEntity.toDomain(): WatchlistItem {
    val alert = AlertSettings(
        enabled = alertEnabled,
        minScoreForNotify = minScoreForNotify ?: 60,
        quietHoursStart = quietHoursStart,
        quietHoursEnd = quietHoursEnd,
        snoozedUntil = snoozedUntil,
        alwaysNotify = false,
        ignoreMarketMovers = muteMarketMovers
    )
    val snapshot = if (lastSignalScore != null && lastSignalTime != null) {
        SignalSnapshot(
            score = lastSignalScore,
            averageScore = null,
            modeScore = null,
            confidence = lastSignalConfidence ?: 0,
            generatedAt = lastSignalTime
        )
    } else {
        null
    }
    val indicatorAlerts = IndicatorAlertJson.fromJson(indicatorAlertsJson)
    return WatchlistItem(
        symbol = symbol,
        companyName = companyName,
        exchange = exchange,
        addedAt = addedAt,
        alertSettings = alert,
        lastSignal = snapshot,
        notes = notes,
        tags = tags,
        sortOrder = sortOrder,
        lastNotifiedAt = lastNotifiedAt,
        notificationActive = false,
        indicatorAlerts = indicatorAlerts
    )
}
