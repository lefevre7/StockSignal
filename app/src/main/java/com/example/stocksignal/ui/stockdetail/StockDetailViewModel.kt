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
import com.example.stocksignal.data.translation.NewsTranslationService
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
    private val translationService: NewsTranslationService,
    private val intradayDataExporter: IntradayDataExporter,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    private val _uiState = MutableStateFlow(StockDetailUiState())
    val uiState: StateFlow<StockDetailUiState> = _uiState.asStateFlow()

    private var watchlistSnapshot: List<WatchlistItemEntity> = emptyList()
    private var historyJob: Job? = null
    private var aiSignalJob: Job? = null
    private var aiSignalKey: AiSignalKey? = null
    private var aiSignalAppliedKey: AiSignalKey? = null
    private var bandJob: Job? = null
    private var dailyHistory: List<PriceCandle> = emptyList()

    /** True once this ticker's daily history has loaded or failed; until then a daily-bar score is pending. */
    private var dailyHistoryLoaded = false
    private var localModelDownloadJob: Job? = null
    private var pendingTranslation: PendingTranslation? = null
    private val promptedTranslationTickers = mutableSetOf<String>()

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
        pendingTranslation = null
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
                translationMessage = null,
                translationToastMessage = null,
                showTranslationPrompt = false,
                translationPromptTitle = null,
                translationPromptMessage = null,
                translationPromptType = null,
                translationDownloadProgress = null,
                translationDownloadInProgress = false,
                showTranslationRetry = false,
                offlineTranslationEnabled = false,
                localModelAvailable = false,
                localModelIncompatible = false,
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
                            translationMessage = null,
                            translationToastMessage = null,
                            showTranslationRetry = false,
                            overviewError = null
                        )
                    }
                    translateNewsIfNeeded(ticker, overview.news)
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
                            news = emptyList(),
                            translationMessage = null,
                            translationToastMessage = null,
                            showTranslationRetry = false
                        )
                    }
                }
            }
        }
    }

    fun dismissTranslationPrompt() {
        val state = _uiState.value
        if (state.translationDownloadInProgress &&
            state.translationPromptType == TranslationPromptType.LOCAL_MODEL
        ) {
            _uiState.update { it.copy(showTranslationPrompt = false) }
            return
        }
        pendingTranslation = null
        _uiState.update {
            it.copy(
                showTranslationPrompt = false,
                translationPromptTitle = null,
                translationPromptMessage = null,
                translationPromptType = null,
                translationDownloadProgress = null,
                translationDownloadInProgress = false
            )
        }
    }

    fun clearTranslationToast() {
        _uiState.update { it.copy(translationToastMessage = null) }
    }

    fun requestOfflineModelDownload() {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        val news = _uiState.value.news
        if (news.isEmpty()) return
        viewModelScope.launch {
            try {
                settingsRepository.setOfflineTranslationEnabled(true)
                _uiState.update {
                    it.copy(
                        translationMessage = null,
                        translationToastMessage = null,
                        offlineTranslationEnabled = true
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enable offline translation before download.", e)
                _uiState.update {
                    it.copy(
                        translationMessage = "Failed to enable offline translation.",
                        showTranslationRetry = true
                    )
                }
                return@launch
            }
            showLocalModelPrompt(ticker, news, forcePrompt = true)
        }
    }

    fun retryTranslationDownload() {
        val ticker = _uiState.value.ticker
        if (ticker.isBlank()) return
        val news = _uiState.value.news
        if (news.isEmpty()) return
        Log.d(TAG, "Manual retry for offline translation model download.")
        viewModelScope.launch {
            val currentState = _uiState.value
            val offlineEnabled = resolveOfflineTranslationEnabled()
            _uiState.update { it.copy(offlineTranslationEnabled = offlineEnabled) }
            if (!offlineEnabled) {
                Log.w(TAG, "Offline translation disabled; cannot download local model.")
                _uiState.update {
                    it.copy(
                        translationMessage = "Enable offline translation in Settings to download the 1B model.",
                        showTranslationPrompt = false,
                        translationPromptTitle = null,
                        translationPromptMessage = null,
                        translationPromptType = null,
                        translationDownloadProgress = null,
                        translationDownloadInProgress = false,
                        showTranslationRetry = false
                    )
                }
                return@launch
            }
            if (currentState.showTranslationPrompt &&
                currentState.translationPromptType == TranslationPromptType.LOCAL_MODEL &&
                !currentState.translationDownloadInProgress
            ) {
                val pending = pendingTranslation
                    ?: PendingTranslation(ticker, news, TranslationPromptType.LOCAL_MODEL)
                pendingTranslation = pending
                beginLocalModelDownload(pending)
            } else {
                showLocalModelPrompt(ticker, news, forcePrompt = true)
            }
        }
    }

    private suspend fun showLocalModelPrompt(
        ticker: String,
        news: List<StockNewsItem>,
        forcePrompt: Boolean
    ) {
        val offlineEnabled = resolveOfflineTranslationEnabled()
        if (!offlineEnabled) {
            Log.w(TAG, "Offline translation disabled; skipping local model prompt.")
            if (!forcePrompt) return
            _uiState.update {
                it.copy(
                    translationMessage = "Enable offline translation in Settings to download the 1B model.",
                    showTranslationPrompt = false,
                    translationPromptTitle = null,
                    translationPromptMessage = null,
                    translationPromptType = null,
                    translationDownloadProgress = null,
                    translationDownloadInProgress = false,
                    showTranslationRetry = false
                )
            }
            return
        }
        if (localModelDownloadJob?.isActive == true) {
            Log.d(TAG, "Local model download already in progress.")
            return
        }
        if (translationService.isLocalModelUsable()) {
            Log.d(TAG, "Local model already available; translating for $ticker.")
            translateNewsSerially(ticker, news, translationService::translateWithLocalModel, "local_model")
            return
        }
        if (!forcePrompt && !shouldPromptForTicker(ticker)) return
        if (forcePrompt) {
            promptedTranslationTickers.add(ticker)
        }
        pendingTranslation = PendingTranslation(
            ticker = ticker,
            news = news,
            promptType = TranslationPromptType.LOCAL_MODEL
        )
        Log.d(TAG, "Showing local model download prompt for $ticker.")
        val expectedBytes = translationService.getLocalModelExpectedBytes()
        val sizeMb = (expectedBytes / (1024 * 1024)).coerceAtLeast(0)
        val sizeLabel = if (expectedBytes > 0) "~${sizeMb}MB" else "unknown size"
        _uiState.update {
            it.copy(
                showTranslationPrompt = true,
                translationPromptTitle = "Download 1B offline translation and scoring model",
                translationPromptMessage = "Download the 1B offline model to translate headlines and score stock buys/sells? " +
                    "Wi-Fi required; uses $sizeLabel.",
                translationPromptType = TranslationPromptType.LOCAL_MODEL,
                translationDownloadProgress = null,
                translationDownloadInProgress = false,
                translationMessage = null,
                translationToastMessage = null,
                showTranslationRetry = false
            )
        }
    }

    private fun beginLocalModelDownload(pending: PendingTranslation) {
        if (localModelDownloadJob?.isActive == true) {
            Log.d(TAG, "Local model download already in progress.")
            return
        }
        localModelDownloadJob = viewModelScope.launch {
            if (translationService.isLocalModelUsable()) {
                Log.d(TAG, "Local model already available; translating for ${pending.ticker}.")
                _uiState.update {
                    it.copy(
                        showTranslationPrompt = false,
                        translationPromptTitle = null,
                        translationPromptMessage = null,
                        translationPromptType = null,
                        translationDownloadProgress = null,
                        translationDownloadInProgress = false
                    )
                }
                translateNewsSerially(
                    pending.ticker,
                    pending.news,
                    translationService::translateWithLocalModel,
                    "local_model"
                )
                return@launch
            }
            if (!translationService.isOnWifi()) {
                Log.w(TAG, "Wifi required for local model download.")
                _uiState.update {
                    it.copy(
                        translationMessage = "Wi-Fi required to download the 1B offline model.",
                        showTranslationPrompt = false,
                        translationPromptTitle = null,
                        translationPromptMessage = null,
                        translationPromptType = null,
                        translationDownloadProgress = null,
                        translationDownloadInProgress = false,
                        showTranslationRetry = true
                    )
                }
                return@launch
            }
            val requiredBytes = translationService.getLocalModelRequiredBytes()
            if (!translationService.hasEnoughStorage(requiredBytes)) {
                Log.w(TAG, "Not enough storage to download local model.")
                _uiState.update {
                    it.copy(
                        translationMessage = "Not enough storage for the 1B offline model.",
                        showTranslationPrompt = false,
                        translationPromptTitle = null,
                        translationPromptMessage = null,
                        translationPromptType = null,
                        translationDownloadProgress = null,
                        translationDownloadInProgress = false,
                        showTranslationRetry = true
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(
                    showTranslationPrompt = true,
                    translationPromptTitle = "Download 1B offline translation and scoring model",
                    translationPromptMessage = "Downloading the 1B offline model for translation and scoring stocks.",
                    translationPromptType = TranslationPromptType.LOCAL_MODEL,
                    translationDownloadProgress = 0,
                    translationDownloadInProgress = true,
                    translationMessage = null,
                    translationToastMessage = null,
                    showTranslationRetry = false
                )
            }
            val success = translationService.downloadLocalModel { progress ->
                _uiState.update { state ->
                    state.copy(
                        translationDownloadProgress = progress,
                        translationDownloadInProgress = true
                    )
                }
            }
            if (!success) {
                Log.w(TAG, "Offline model download failed; attempting asset pack fallback.")
                val assetPackSuccess = translationService.tryFetchLocalModelFromAssetPack()
                if (!assetPackSuccess) {
                    val modelPath = translationService.getLocalModelFilePath()
                    val modelHash = translationService.getLocalModelSha256()
                    val hashLabel = if (modelHash.isNotBlank()) " (SHA-256: $modelHash)" else ""
                    _uiState.update {
                        it.copy(
                            translationMessage = "Offline model download failed. " +
                                "Sideload to $modelPath$hashLabel and retry.",
                            translationDownloadProgress = null,
                            translationDownloadInProgress = false,
                            showTranslationPrompt = false,
                            translationPromptTitle = null,
                            translationPromptMessage = null,
                            translationPromptType = null,
                            showTranslationRetry = true
                        )
                    }
                    return@launch
                }
            }
            _uiState.update {
                it.copy(
                    translationDownloadProgress = null,
                    translationDownloadInProgress = false,
                    showTranslationPrompt = false,
                    translationPromptTitle = null,
                    translationPromptMessage = null,
                    translationPromptType = null,
                    translationMessage = null,
                    translationToastMessage = null,
                    showTranslationRetry = false
                )
            }
            pendingTranslation = null
            translateNewsIfNeeded(pending.ticker, pending.news, allowPrompt = false)
        }
    }

    private fun shouldPromptForTicker(ticker: String): Boolean {
        if (promptedTranslationTickers.contains(ticker)) {
            Log.d(TAG, "Translation prompt already shown for $ticker.")
            return false
        }
        promptedTranslationTickers.add(ticker)
        return true
    }

    private suspend fun translateNewsIfNeeded(
        ticker: String,
        news: List<StockNewsItem>,
        allowPrompt: Boolean = true
    ) {
        if (news.none { shouldTranslate(it) }) return
        val offlineEnabled = resolveOfflineTranslationEnabled()
        val localAvailable = translationService.isLocalModelAvailable()
        val localUsable = offlineEnabled && translationService.isLocalModelUsable()
        val localIncompatible = translationService.isLocalModelIncompatible() || (localAvailable && !localUsable)
        _uiState.update {
            it.copy(
                offlineTranslationEnabled = offlineEnabled,
                localModelAvailable = localAvailable,
                localModelIncompatible = localIncompatible
            )
        }
        Log.d(
            TAG,
            "Translation availability for $ticker. " +
                "localAvailable=$localAvailable, offlineEnabled=$offlineEnabled, localIncompatible=$localIncompatible"
        )
        if (localUsable) {
            translateNewsSerially(ticker, news, translationService::translateWithLocalModel, "local_model")
            return
        }
        if (localIncompatible) {
            Log.e(TAG, "Local models incompatible; offline translation unavailable.")
            val detailMessage = translationService.getLocalModelIncompatibilityMessage()
                ?: "Offline model incompatible with this app version."
            postTranslationWarning(
                ticker,
                "$detailMessage Offline translation unavailable.",
                showRetry = true,
                markIncompatible = true
            )
            return
        }
        if (!offlineEnabled) {
            Log.w(TAG, "Offline translation disabled; cannot offer local model.")
            if (allowPrompt) {
                _uiState.update {
                    it.copy(
                        translationMessage = "Offline translation disabled. " +
                            "Enable offline translation in Settings to download the 1B model.",
                        translationToastMessage = null,
                        showTranslationPrompt = false,
                        translationPromptTitle = null,
                        translationPromptMessage = null,
                        translationPromptType = null,
                        translationDownloadProgress = null,
                        translationDownloadInProgress = false,
                        showTranslationRetry = false
                    )
                }
            }
            return
        }
        if (!allowPrompt) return
        showLocalModelPrompt(ticker, news, forcePrompt = false)
    }

    private fun postTranslationWarning(
        ticker: String,
        message: String,
        showRetry: Boolean = false,
        markIncompatible: Boolean = false
    ) {
        if (_uiState.value.ticker != ticker) return
        _uiState.update {
            it.copy(
                translationMessage = message,
                translationToastMessage = message,
                showTranslationRetry = showRetry,
                localModelIncompatible = it.localModelIncompatible || markIncompatible
            )
        }
    }

    private fun consumeTranslationWarning(ticker: String) {
        val warning = translationService.consumeWarningMessage() ?: return
        if (_uiState.value.ticker != ticker) return
        _uiState.update {
            it.copy(
                translationMessage = warning,
                translationToastMessage = warning
            )
        }
    }

    private suspend fun resolveOfflineTranslationEnabled(): Boolean {
        val settings = settingsRepository.settingsFlow.first()
        if (settings.offlineTranslationEnabled) return true
        return try {
            settingsRepository.setOfflineTranslationEnabled(true)
            Log.i(TAG, "Forced offline translation enabled by default.")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to force-enable offline translation", e)
            false
        }
    }

    private suspend fun translateNewsSerially(
        ticker: String,
        news: List<StockNewsItem>,
        translator: suspend (String) -> String?,
        providerLabel: String,
        clearMessages: Boolean = true
    ) {
        val updated = news.toMutableList()
        Log.d(TAG, "Translating news for $ticker using $providerLabel.")
        if (_uiState.value.ticker == ticker && clearMessages) {
            _uiState.update {
                it.copy(
                    translationMessage = null,
                    translationToastMessage = null,
                    showTranslationRetry = false
                )
            }
        }
        if (providerLabel == "local_model" && translationService.isLocalModelIncompatible()) {
            Log.e(TAG, "Local models incompatible; stopping offline translation.")
            if (_uiState.value.ticker == ticker) {
                val detailMessage = translationService.getLocalModelIncompatibilityMessage()
                    ?: "Offline model incompatible."
                postTranslationWarning(
                    ticker,
                    "$detailMessage Offline translation unavailable.",
                    markIncompatible = true
                )
            }
            return
        }
        for (index in updated.indices) {
            val item = updated[index]
            if (!shouldTranslate(item)) continue
            val input = buildTranslationInput(item)
            if (input.isBlank()) continue
            val translated = translateWithRetry(input, translator, providerLabel)
            consumeTranslationWarning(ticker)
            if (providerLabel == "local_model" && translated == null) {
                val localUsable = translationService.isLocalModelUsable()
                if (!localUsable) {
                    Log.e(TAG, "Local model became unusable; stopping offline translation.")
                    val detailMessage = translationService.getLocalModelIncompatibilityMessage()
                        ?: "Offline model unavailable."
                    postTranslationWarning(
                        ticker,
                        "$detailMessage Offline translation unavailable.",
                        markIncompatible = true
                    )
                    return
                }
            }
            if (providerLabel == "local_model" && translationService.isLocalModelIncompatible()) {
                Log.e(TAG, "Local model became incompatible during translation; stopping offline translation.")
                if (_uiState.value.ticker == ticker) {
                    val detailMessage = translationService.getLocalModelIncompatibilityMessage()
                        ?: "Offline model incompatible."
                    postTranslationWarning(
                        ticker,
                        "$detailMessage Offline translation unavailable.",
                        markIncompatible = true
                    )
                }
                return
            }
            if (translated == null) continue
            val updatedItem = item.copy(
                translatedTitle = translated,
                translatedPublishedAtText = null
            )
            updated[index] = updatedItem
            if (_uiState.value.ticker == ticker) {
                _uiState.update { it.copy(news = updated.toList()) }
                stockRepository.updateOverviewNews(ticker, updated.toList())
            }
        }
    }

    private suspend fun translateWithRetry(
        input: String,
        translator: suspend (String) -> String?,
        providerLabel: String
    ): String? {
        repeat(2) { attempt ->
            val translated = translator(input) ?: return@repeat
            if (isTranslationAcceptable(input, translated)) {
                return translated.trim()
            }
            if (attempt == 0) {
                Log.w(TAG, "Translation matched input via $providerLabel, retrying once.")
            }
        }
        Log.w(TAG, "Translation failed or unchanged after retry via $providerLabel.")
        return null
    }

    private fun shouldTranslate(item: StockNewsItem): Boolean {
        return item.translatedTitle.isNullOrBlank() && item.title.isNotBlank()
    }

    private fun buildTranslationInput(item: StockNewsItem): String {
        return item.title.trim()
    }

    private fun isTranslationAcceptable(input: String, translated: String): Boolean {
        val cleaned = translated.trim()
        return cleaned.isNotEmpty() && cleaned != input.trim()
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
        _uiState.update {
            it.copy(
                isLoading = false,
                errorMessage = null,
                series = series,
                signal = baseSignal,
                scorePending = scorePending,
                indicators = indicators,
                scoringRange = scoringRange
            )
        }
        if (dailyHistory.isNotEmpty()) {
            updateBand()
        }
        if (scorePending) return
        val aiKey = AiSignalKey(
            ticker = ticker,
            range = scoringRange,
            lastCandleTime = scoringSeries.last().time,
            candleCount = scoringSeries.size
        )
        if (baseSignal == null) {
            aiSignalKey = null
            return
        }
        if (aiSignalAppliedKey == aiKey) {
            Log.d(TAG, "AI signal already applied for $ticker/$range; skipping.")
            return
        }
        if (aiSignalJob?.isActive == true && aiSignalKey == aiKey) {
            Log.d(TAG, "AI signal already in progress for $ticker/$range; skipping.")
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
                _uiState.update { current ->
                    if (current.ticker == ticker && current.range == range) {
                        aiSignalAppliedKey = aiKey
                        current.copy(signal = cachedSignal, aiGenerationState = AiGenerationState.COMPLETE)
                    } else {
                        current
                    }
                }
            } else {
                // No cache, so set state to GENERATING
                _uiState.update { it.copy(aiGenerationState = AiGenerationState.GENERATING) }
            }

            // Now generate fresh AI score (will update cache and UI when complete)
            Log.d(TAG, "Starting AI signal computation for $ticker/$range")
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
                _uiState.update { current ->
                    // Only apply if still viewing the same ticker and range, and not already applied from cache
                    if (current.ticker != ticker || current.range != range) {
                        Log.d(TAG, "Skipping AI signal update: context changed (ticker=${current.ticker}/$ticker, range=${current.range}/$range)")
                        current.copy(aiGenerationState = AiGenerationState.IDLE)
                    } else if (aiSignalAppliedKey == aiKey) {
                        // Already applied from cache, but update anyway in case AI generated a fresher result
                        Log.d(TAG, "Updating AI signal (cache was already applied) for $ticker")
                        current.copy(signal = aiSignal, aiGenerationState = AiGenerationState.COMPLETE)
                    } else {
                        Log.d(TAG, "Applying AI signal to UI for $ticker")
                        aiSignalAppliedKey = aiKey
                        current.copy(signal = aiSignal, aiGenerationState = AiGenerationState.COMPLETE)
                    }
                }
            } else {
                Log.w(TAG, "AI signal returned null for $ticker")
                // ERROR state already set in catch block if it was an exception
            }
        }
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

    private data class PendingTranslation(
        val ticker: String,
        val news: List<StockNewsItem>,
        val promptType: TranslationPromptType
    )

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

enum class TranslationPromptType {
    LOCAL_MODEL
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
    val translationMessage: String? = null,
    val translationToastMessage: String? = null,
    val showTranslationPrompt: Boolean = false,
    val translationPromptTitle: String? = null,
    val translationPromptMessage: String? = null,
    val translationPromptType: TranslationPromptType? = null,
    val translationDownloadProgress: Int? = null,
    val translationDownloadInProgress: Boolean = false,
    val showTranslationRetry: Boolean = false,
    val offlineTranslationEnabled: Boolean = false,
    val localModelAvailable: Boolean = false,
    val localModelIncompatible: Boolean = false,
    val overviewError: String? = null,
    val aiGenerationState: AiGenerationState = AiGenerationState.IDLE,
    val band: RangeBand? = null,
    val unusualMove: UnusualMove? = null,
    /** The range the score was computed on: the chart's, or the holding period's daily window (11A). */
    val scoringRange: ChartRange? = null,
    /** True while a Weeks/Months/Years score waits for the daily bars; the badge then shows "Scoring…". */
    val scorePending: Boolean = false
)
