package com.example.stocksignal.ui.stockdetail

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.stocksignal.data.local.entity.WatchlistItemEntity
import com.example.stocksignal.data.local.repository.WatchlistRepository
import com.example.stocksignal.data.repository.SignalsRepository
import com.example.stocksignal.data.repository.StockRepository
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.stooq.model.Result
import com.example.stocksignal.domain.model.IndicatorAlertDefaults
import com.example.stocksignal.domain.model.IndicatorAlertJson
import com.example.stocksignal.domain.model.IndicatorAlertSetting
import com.example.stocksignal.domain.model.IndicatorMetric
import com.example.stocksignal.domain.model.AlertDirection
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.NotificationEvent
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.StockNewsItem
import com.example.stocksignal.domain.model.StockOverview
import com.example.stocksignal.domain.model.SignalResult
import com.example.stocksignal.domain.model.TechnicalIndicators
import com.example.stocksignal.domain.signal.IndicatorCalculator
import com.example.stocksignal.domain.signal.SignalEngine
import com.example.stocksignal.domain.export.IntradayDataExporter
import com.example.stocksignal.domain.export.ExportResult
import com.example.stocksignal.ui.model.AiGenerationState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.example.stocksignal.domain.signal.RangeBand
import com.example.stocksignal.domain.signal.RangeBandCalculator
import com.example.stocksignal.domain.signal.ScoringBars
import com.example.stocksignal.domain.signal.UnusualMove
import java.time.LocalDateTime
import javax.inject.Inject

@HiltViewModel
class StockDetailViewModel @Inject constructor(
    private val stockRepository: StockRepository,
    private val signalsRepository: SignalsRepository,
    private val watchlistRepository: WatchlistRepository,
    private val settingsRepository: SettingsRepository,
    private val intradayDataExporter: IntradayDataExporter,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    private val _uiState = MutableStateFlow(StockDetailUiState())
    val uiState: StateFlow<StockDetailUiState> = _uiState.asStateFlow()

    private var watchlistSnapshot: List<WatchlistItemEntity> = emptyList()
    private var historyJob: Job? = null
    private var aiSignalJob: Job? = null
    /** The bars the latest AI request is for; a result for any other key is stale and is dropped. */
    private var aiSignalKey: AiSignalKey? = null
    private var aiSignalAppliedKey: AiSignalKey? = null

    /** The signal (with its AI fields) last shown for [aiSignalAppliedKey]. */
    private var aiSignalApplied: SignalResult? = null
    private var bandJob: Job? = null
    private var dailyHistory: List<PriceCandle> = emptyList()

    /** True once this ticker's daily history has loaded or failed; until then a daily-bar score is pending. */
    private var dailyHistoryLoaded = false

    init {
        observeWatchlist()
        viewModelScope.launch {
            val settings = settingsRepository.settingsFlow.first()
            _uiState.update { it.copy(range = settings.selectedChartRange) }
            val tickerArg = savedStateHandle.get<String>(ARG_TICKER).orEmpty()
            val eventIdArg = savedStateHandle.get<String>(ARG_EVENT_ID)
            val openAlertsArg = savedStateHandle.get<Boolean>(ARG_OPEN_ALERTS) ?: false
            _uiState.update {
                it.copy(
                    highlightEventId = eventIdArg,
                    openAlerts = openAlertsArg
                )
            }
            if (tickerArg.isNotBlank()) {
                setTicker(tickerArg)
            }
        }
    }

    fun setTicker(ticker: String) {
        if (ticker.isBlank() || ticker == _uiState.value.ticker) return
        _uiState.update {
            it.copy(
                ticker = ticker,
                companyName = null,
                exchange = null,
                errorMessage = null,
                tags = emptyList(),
                indicatorAlerts = emptyList(),
                marketCap = null,
                peRatio = null,
                dividend = null,
                week52High = null,
                week52Low = null,
                news = emptyList(),
                overviewError = null,
                band = null,
                unusualMove = null
            )
        }
        dailyHistory = emptyList()
        dailyHistoryLoaded = false
        updateWatchlistMetadata()
        startHistoryObserver(ticker)
        loadSeries()
        loadOverview()
        loadBand()
    }

    fun selectRange(range: ChartRange) {
        if (range == _uiState.value.range) return
        _uiState.update { it.copy(range = range) }
        viewModelScope.launch {
            settingsRepository.setSelectedChartRange(range)
        }
        loadSeries()
    }

    fun refresh() {
        loadSeries(forceRefresh = true)
        loadOverview(forceRefresh = true)
        loadBand(forceRefresh = true)
    }

    /** Loads five years of daily bars, then computes the likely-range band and the unusual-move flag. */
    private fun loadBand(forceRefresh: Boolean = false) {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        bandJob?.cancel()
        bandJob = viewModelScope.launch {
            val daily = when (val result = stockRepository.getDailyHistory(ticker, forceRefresh)) {
                is Result.Success -> result.data
                is Result.Error -> {
                    Log.w(TAG, "Daily history unavailable for $ticker: ${result.message}")
                    null
                }
            }
            // setTicker cancels this job, so a stale ticker's bars never land here. A failed or empty refresh
            // keeps the bars already loaded.
            val fresh = daily?.takeIf { it.isNotEmpty() }
            if (fresh != null) dailyHistory = fresh
            val firstLoad = !dailyHistoryLoaded
            dailyHistoryLoaded = true
            updateBand()
            // A daily-bar holding period scores now: on the new daily bars, or, if the first load failed, on the
            // chart's own bars (11A). Until then its score was pending.
            val state = _uiState.value
            if (state.series.isNotEmpty() && (firstLoad || fresh != null) &&
                ScoringBars.usesDailyBars(settingsRepository.settingsFlow.first().holdingPeriod)
            ) {
                handleSeriesSuccess(state.series, state.range)
            }
        }
    }

    /**
     * Band over the holding period's horizon, centred on the latest price (from the chart or the
     * daily bars, whichever is newer), and the latest price's move against the band's daily size.
     */
    private suspend fun updateBand() {
        val holdingPeriod = settingsRepository.settingsFlow.first().holdingPeriod
        // Nothing below suspends, so the ticker can't change before the state is updated.
        val state = _uiState.value
        val daily = dailyHistory
        val latest = listOfNotNull(state.series.lastOrNull(), daily.lastOrNull()).maxByOrNull { it.time }
        val band = latest?.let {
            RangeBandCalculator.compute(
                dailyCloses = daily.map { candle -> candle.close },
                horizonDays = RangeBandCalculator.horizonDays(holdingPeriod),
                center = it.close
            )
        }
        val move = if (band != null && latest != null) {
            RangeBandCalculator.unusualMove(daily, band, latest.close, latest.time.toLocalDate())
        } else {
            null
        }
        _uiState.update { it.copy(band = band, unusualMove = move) }
    }

    fun toggleWatchlist() {
        val state = _uiState.value
        if (state.ticker.isBlank()) return
        viewModelScope.launch {
            val existing = watchlistRepository.getBySymbol(state.ticker)
            if (existing != null) {
                watchlistRepository.deleteBySymbol(state.ticker)
                _uiState.update { it.copy(inWatchlist = false, alertEnabled = false, tags = emptyList()) }
            } else {
                val entity = buildWatchlistEntry(
                    tags = state.tags,
                    indicatorAlertsJson = null,
                    alertEnabled = true
                )
                watchlistRepository.upsert(entity)
            }
        }
    }

    fun loadIndicatorAlerts() {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        viewModelScope.launch {
            val entry = watchlistRepository.getBySymbol(ticker)
            val stored = IndicatorAlertJson.fromJson(entry?.indicatorAlertsJson)
            val resolved = if (stored.isEmpty()) {
                IndicatorAlertDefaults.defaultAlerts()
            } else {
                stored
            }
            _uiState.update { it.copy(indicatorAlerts = resolved) }
        }
    }

    fun updateIndicatorAlert(
        metric: IndicatorMetric,
        enabled: Boolean? = null,
        threshold: Double? = null,
        direction: AlertDirection? = null
    ) {
        _uiState.update { state ->
            val base = if (state.indicatorAlerts.isEmpty()) {
                IndicatorAlertDefaults.defaultAlerts()
            } else {
                state.indicatorAlerts
            }
            val updated = base.map { alert ->
                if (alert.metric != metric) {
                    alert
                } else {
                    alert.copy(
                        enabled = enabled ?: alert.enabled,
                        threshold = threshold ?: alert.threshold,
                        direction = direction ?: alert.direction
                    )
                }
            }
            state.copy(indicatorAlerts = updated)
        }
    }

    fun saveIndicatorAlerts() {
        val state = _uiState.value
        val ticker = state.ticker
        if (ticker.isBlank()) return
        viewModelScope.launch {
            val alerts = state.indicatorAlerts
            val enabledAlerts = alerts.any { it.enabled }
            val encoded = IndicatorAlertJson.toJson(alerts)
            val existing = watchlistRepository.getBySymbol(ticker)
            if (existing == null) {
                val entity = buildWatchlistEntry(
                    tags = state.tags,
                    indicatorAlertsJson = encoded,
                    alertEnabled = enabledAlerts
                )
                watchlistRepository.upsert(entity)
                _uiState.update { it.copy(inWatchlist = true, alertEnabled = enabledAlerts) }
            } else {
                val updated = existing.copy(
                    alertEnabled = existing.alertEnabled || enabledAlerts,
                    indicatorAlertsJson = encoded
                )
                watchlistRepository.upsert(updated)
                _uiState.update { it.copy(alertEnabled = updated.alertEnabled, inWatchlist = true) }
            }
        }
    }

    fun addTag(rawTag: String) {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        val tag = rawTag.trim()
        if (tag.isBlank()) return
        viewModelScope.launch {
            val existing = watchlistRepository.getBySymbol(ticker)
            val updatedTags = mergeTags(existing?.tags.orEmpty(), tag)
            if (existing == null) {
                val entity = buildWatchlistEntry(
                    tags = updatedTags,
                    indicatorAlertsJson = null,
                    alertEnabled = true
                )
                watchlistRepository.upsert(entity)
                _uiState.update { it.copy(inWatchlist = true, tags = updatedTags) }
            } else if (updatedTags != existing.tags) {
                watchlistRepository.upsert(existing.copy(tags = updatedTags))
                _uiState.update { it.copy(tags = updatedTags) }
            }
        }
    }

    fun removeTag(tag: String) {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        viewModelScope.launch {
            val existing = watchlistRepository.getBySymbol(ticker) ?: return@launch
            val updatedTags = existing.tags.filterNot { it.equals(tag, ignoreCase = true) }
            if (updatedTags != existing.tags) {
                watchlistRepository.upsert(existing.copy(tags = updatedTags))
                _uiState.update { it.copy(tags = updatedTags) }
            }
        }
    }

    fun exportHistoricalData(outputFile: java.io.File) {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        viewModelScope.launch {
            when (val result = intradayDataExporter.exportToCSV(ticker, outputFile)) {
                is ExportResult.Success -> {
                    _uiState.update {
                        it.copy(
                            exportMessage = "Exported ${result.rowCount} candles " +
                                "from ${result.dateRange.first} to ${result.dateRange.second} " +
                                "to ${outputFile.name}"
                        )
                    }
                }
                is ExportResult.NoData -> {
                    _uiState.update {
                        it.copy(exportMessage = "No historical data available for $ticker")
                    }
                }
                is ExportResult.Error -> {
                    _uiState.update {
                        it.copy(exportMessage = "Export failed: ${result.message}")
                    }
                }
            }
        }
    }

    private fun loadOverview(forceRefresh: Boolean = false) {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        viewModelScope.launch {
            when (val result = stockRepository.getStockOverview(ticker, forceRefresh)) {
                is Result.Success -> {
                    val overview = result.data
                    _uiState.update {
                        it.copy(
                            marketCap = overview.marketCap,
                            peRatio = overview.peRatio,
                            dividend = overview.dividend,
                            week52High = overview.week52High,
                            week52Low = overview.week52Low,
                            news = overview.news,
                            overviewError = null
                        )
                    }
                }
                is Result.Error -> {
                    _uiState.update {
                        it.copy(
                            overviewError = result.message,
                            marketCap = null,
                            peRatio = null,
                            dividend = null,
                            week52High = null,
                            week52Low = null,
                            news = emptyList()
                        )
                    }
                }
            }
        }
    }

    private fun observeWatchlist() {
        viewModelScope.launch {
            watchlistRepository.watchlistFlow.collectLatest { items ->
                watchlistSnapshot = items
                updateWatchlistMetadata()
            }
        }
    }

    private fun updateWatchlistMetadata() {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        val entry = watchlistSnapshot.firstOrNull { it.symbol == ticker }
        _uiState.update {
            it.copy(
                companyName = entry?.companyName ?: it.companyName,
                exchange = entry?.exchange ?: it.exchange,
                inWatchlist = entry != null,
                alertEnabled = entry?.alertEnabled ?: it.alertEnabled,
                tags = entry?.tags ?: emptyList()
            )
        }
    }

    private fun startHistoryObserver(ticker: String) {
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            signalsRepository.eventsForTicker(ticker).collectLatest { events ->
                _uiState.update { it.copy(history = events) }
            }
        }
    }

    private fun loadSeries(forceRefresh: Boolean = false) {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        val range = _uiState.value.range
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            if (range == ChartRange.FIVE_DAY || range == ChartRange.ONE_MONTH || range == ChartRange.SIX_MONTH) {
                viewModelScope.launch {
                    stockRepository.refreshIntradayHistory(ticker, range)
                }
            }
            when (val result = stockRepository.getSeriesForDetail(ticker, range, forceRefresh)) {
                is Result.Success -> handleSeriesSuccess(result.data, range)
                is Result.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = result.message,
                            series = emptyList(),
                            signal = null,
                            scorePending = false,
                            indicators = null
                        )
                    }
                }
            }
        }
    }

    private suspend fun handleSeriesSuccess(series: List<PriceCandle>, range: ChartRange) {
        if (series.isEmpty()) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    errorMessage = "No data available.",
                    series = emptyList(),
                    signal = null,
                    scorePending = false,
                    indicators = null
                )
            }
            return
        }

        val state = _uiState.value
        val overview = if (
            state.marketCap != null ||
            state.peRatio != null ||
            state.dividend != null ||
            state.week52High != null ||
            state.week52Low != null ||
            state.news.isNotEmpty()
        ) {
            StockOverview(
                symbol = state.ticker,
                marketCap = state.marketCap,
                peRatio = state.peRatio,
                dividend = state.dividend,
                week52High = state.week52High,
                week52Low = state.week52Low,
                news = state.news
            )
        } else {
            null
        }
        val indicators = computeIndicators(series)
        val ticker = state.ticker
        // Weeks, Months and Years score daily bars whatever chart is on screen (answer 11A). Their score waits
        // for the daily history (loadBand) so the badge never shows a score from the chart's bars and then
        // changes; if the history can't be had, the chart's own bars are scored.
        var scoringSeries = series
        var scoringRange = range
        var scorePending = false
        val bandHistory = dailyHistory.ifEmpty { null }
        val baseSignal = try {
            val holdingPeriod = settingsRepository.settingsFlow.first().holdingPeriod
            if (ScoringBars.usesDailyBars(holdingPeriod) && !dailyHistoryLoaded) {
                scorePending = true
                scoringRange = ScoringBars.scoringRange(holdingPeriod, range)
                null
            } else {
                scoringSeries = ScoringBars.select(holdingPeriod, series, bandHistory.orEmpty())
                if (scoringSeries !== series) scoringRange = ScoringBars.scoringRange(holdingPeriod, range)
                SignalEngine.computeSignal(scoringSeries, scoringRange, holdingPeriod, bandHistory = bandHistory)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compute base signal for $ticker", e)
            null
        }
        val aiKey = if (scorePending || baseSignal == null) {
            null
        } else {
            AiSignalKey(
                ticker = ticker,
                range = scoringRange,
                lastCandleTime = scoringSeries.last().time,
                candleCount = scoringSeries.size
            )
        }
        // On Weeks/Months/Years every chart range scores the same daily window, so a chart switch or a refresh with no
        // new bar gives the same key: keep the AI score already shown for it instead of dropping it.
        val alreadyApplied = aiKey != null && aiSignalAppliedKey == aiKey
        _uiState.update {
            it.copy(
                isLoading = false,
                errorMessage = null,
                series = series,
                signal = if (alreadyApplied) aiSignalApplied ?: baseSignal else baseSignal,
                scorePending = scorePending,
                indicators = indicators,
                scoringRange = scoringRange
            )
        }
        if (dailyHistory.isNotEmpty()) {
            updateBand()
        }
        if (scorePending) return
        if (aiKey == null) {
            aiSignalKey = null
            return
        }
        if (alreadyApplied) {
            Log.d(TAG, "AI signal already applied for $ticker/$scoringRange; keeping it.")
            return
        }
        if (aiSignalJob?.isActive == true && aiSignalKey == aiKey) {
            Log.d(TAG, "AI signal already in progress for $ticker/$scoringRange; skipping.")
            return
        }
        if (aiSignalKey != null && aiSignalKey != aiKey) {
            aiSignalJob?.cancel()
        }
        aiSignalKey = aiKey

        // Set state to QUEUED immediately
        _uiState.update { it.copy(aiGenerationState = AiGenerationState.QUEUED) }

        // Launch async job that first checks cache, updates UI if found, then generates fresh score
        aiSignalJob = viewModelScope.launch {
            // First check cache synchronously and update UI immediately if available
            val cachedSignal = try {
                signalsRepository.checkCachedSignal(ticker, scoringSeries, scoringRange, bandHistory)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check cached signal for $ticker", e)
                null
            }

            if (cachedSignal != null) {
                Log.d(TAG, "Cache hit for $ticker: immediately updating UI with aiScore=${cachedSignal.aiScore}")
                applyAiSignal(ticker, aiKey, cachedSignal)
            } else {
                // No cache, so set state to GENERATING
                _uiState.update { it.copy(aiGenerationState = AiGenerationState.GENERATING) }
            }

            // Now generate fresh AI score (will update cache and UI when complete)
            Log.d(TAG, "Starting AI signal computation for $ticker/$scoringRange")
            val aiSignal = try {
                signalsRepository.computeSignal(ticker, scoringSeries, scoringRange, overview, bandHistory = bandHistory)
            } catch (e: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "AI signal computation cancelled for $ticker")
                _uiState.update { it.copy(aiGenerationState = AiGenerationState.IDLE) }
                throw e // Re-throw to properly cancel the coroutine
            } catch (e: Exception) {
                Log.e(TAG, "AI signal computation failed for $ticker", e)
                _uiState.update { it.copy(aiGenerationState = AiGenerationState.ERROR) }
                null
            }
            if (aiSignal != null) {
                Log.d(TAG, "AI signal ready for $ticker: aiScore=${aiSignal.aiScore}, aiConf=${aiSignal.aiConfidence}")
                if (!applyAiSignal(ticker, aiKey, aiSignal)) {
                    _uiState.update { it.copy(aiGenerationState = AiGenerationState.IDLE) }
                }
            } else {
                Log.w(TAG, "AI signal returned null for $ticker")
                // ERROR state already set in catch block if it was an exception
            }
        }
    }

    /**
     * Shows [signal] (with its AI score) if it is still for the bars being shown: same ticker and the same scoring key.
     * The key, not the chart range, decides: on Weeks/Months/Years every chart range scores the same daily bars.
     * Returns false when the result is stale.
     */
    private fun applyAiSignal(ticker: String, key: AiSignalKey, signal: SignalResult): Boolean {
        if (_uiState.value.ticker != ticker || aiSignalKey != key) {
            Log.d(TAG, "Skipping AI signal update for $ticker: the bars on screen changed.")
            return false
        }
        aiSignalAppliedKey = key
        aiSignalApplied = signal
        _uiState.update { it.copy(signal = signal, aiGenerationState = AiGenerationState.COMPLETE) }
        return true
    }

    private fun computeIndicators(series: List<PriceCandle>): TechnicalIndicators {
        val closes = series.map { it.close }
        val macd = IndicatorCalculator.macd(closes)
        return TechnicalIndicators(
            rsi14 = IndicatorCalculator.rsi(closes, 14),
            macd = macd?.macd,
            macdSignal = macd?.signal,
            macdHistogram = macd?.histogram,
            sma5 = IndicatorCalculator.sma(closes, 5),
            sma20 = IndicatorCalculator.sma(closes, 20),
            sma50 = IndicatorCalculator.sma(closes, 50),
            sma200 = IndicatorCalculator.sma(closes, 200),
            atr14 = IndicatorCalculator.atr(series, 14)
        )
    }

    private fun buildWatchlistEntry(
        tags: List<String>,
        indicatorAlertsJson: String?,
        alertEnabled: Boolean
    ): WatchlistItemEntity {
        val state = _uiState.value
        val maxSort = watchlistSnapshot.mapNotNull { it.sortOrder }.maxOrNull()
        val nextOrder = (maxSort ?: (watchlistSnapshot.size - 1)).coerceAtLeast(-1) + 1
        return WatchlistItemEntity(
            symbol = state.ticker,
            companyName = state.companyName ?: state.ticker,
            exchange = state.exchange,
            addedAt = LocalDateTime.now(),
            alertEnabled = alertEnabled,
            minScoreForNotify = 60,
            quietHoursStart = null,
            quietHoursEnd = null,
            snoozedUntil = null,
            lastSignalScore = null,
            lastSignalLabel = null,
            lastSignalConfidence = null,
            lastSignalTime = null,
            notes = null,
            sortOrder = nextOrder,
            tags = tags,
            muteMarketMovers = false,
            lastNotifiedAt = null,
            indicatorAlertsJson = indicatorAlertsJson
        )
    }

    private fun mergeTags(existing: List<String>, newTag: String): List<String> {
        if (existing.any { it.equals(newTag, ignoreCase = true) }) return existing
        return existing + newTag
    }


    private data class AiSignalKey(
        val ticker: String,
        val range: ChartRange,
        val lastCandleTime: LocalDateTime,
        val candleCount: Int
    )

    companion object {
        const val ARG_TICKER = "ticker"
        const val ARG_EVENT_ID = "eventId"
        const val ARG_OPEN_ALERTS = "openAlerts"
        private const val TAG = "StockDetailViewModel"
    }
}

data class StockDetailUiState(
    val ticker: String = "",
    val companyName: String? = null,
    val exchange: String? = null,
    val inWatchlist: Boolean = false,
    val alertEnabled: Boolean = false,
    val tags: List<String> = emptyList(),
    val range: ChartRange = ChartRange.ONE_DAY,
    val series: List<PriceCandle> = emptyList(),
    val signal: SignalResult? = null,
    val indicators: TechnicalIndicators? = null,
    val history: List<NotificationEvent> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val highlightEventId: String? = null,
    val indicatorAlerts: List<IndicatorAlertSetting> = emptyList(),
    val openAlerts: Boolean = false,
    val exportMessage: String? = null,
    val marketCap: Double? = null,
    val peRatio: Double? = null,
    val dividend: Double? = null,
    val week52High: Double? = null,
    val week52Low: Double? = null,
    val news: List<StockNewsItem> = emptyList(),
    val overviewError: String? = null,
    val aiGenerationState: AiGenerationState = AiGenerationState.IDLE,
    val band: RangeBand? = null,
    val unusualMove: UnusualMove? = null,
    /** The range the score was computed on: the chart's, or the holding period's daily window (11A). */
    val scoringRange: ChartRange? = null,
    /** True while a Weeks/Months/Years score waits for the daily bars; the badge then shows "Scoring…". */
    val scorePending: Boolean = false
)
