package com.example.stocksignal.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import com.example.stocksignal.data.translation.LocalModelSpec
import com.example.stocksignal.ui.components.AiModelText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class ModelDownloadState(
    val isDownloading: Boolean = false,
    val progress: Int = 0,
    val isComplete: Boolean = false,
    val error: String? = null,
    /** Not on Wi-Fi: the screen asks before the download uses mobile data (answer 98). */
    val askMobileData: Boolean = false,
    /** What that question says: the model's name and size. */
    val mobileDataMessage: String? = null
)

/** The model recommended for this phone right now (answers 54A, 55A, 64), shown on the download step. */
data class OnboardingModelInfo(
    val id: String,
    val label: String,
    val downloadSize: String,
    val title: String,
    val reason: String,
    val note: String
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val localModelService: LocalModelService
) : ViewModel() {

    private val _modelDownloadState = MutableStateFlow(ModelDownloadState())
    val modelDownloadState: StateFlow<ModelDownloadState> = _modelDownloadState.asStateFlow()
    private val _recommendedModel = MutableStateFlow<OnboardingModelInfo?>(null)
    val recommendedModel: StateFlow<OnboardingModelInfo?> = _recommendedModel.asStateFlow()

    init {
        viewModelScope.launch {
            _recommendedModel.value = withContext(Dispatchers.IO) { recommendedSpecInfo() }
        }
    }

    /** True when any of the models is on the phone (its file is there). */
    fun isModelAlreadyAvailable(): Boolean = localModelService.getActiveModel() != null

    /** Downloads the model recommended for this phone right now; the others are in Settings → AI model. */
    fun downloadModel() = startDownload(allowMobileData = false)

    private fun recommendedSpecInfo(): OnboardingModelInfo {
        val rec = localModelService.recommendModel()
        return OnboardingModelInfo(
            id = rec.spec.id,
            label = rec.spec.label,
            downloadSize = AiModelText.downloadSize(rec.spec.expectedBytes),
            title = AiModelText.recommendationTitle(rec),
            reason = AiModelText.recommendationReason(rec),
            note = AiModelText.modelNote(rec.spec, rec.spec.referenceFor(rec.backend))
        )
    }

    private suspend fun recommendedSpec(): LocalModelSpec {
        val info = _recommendedModel.value ?: withContext(Dispatchers.IO) { recommendedSpecInfo() }.also {
            _recommendedModel.value = it
        }
        return localModelService.getModels().firstOrNull { it.id == info.id } ?: LocalModelSpec.GEMMA_4_E2B
    }

    /** The user chose "Download anyway" off Wi-Fi; the question closes at once. */
    fun downloadOnMobileData() {
        _modelDownloadState.value = ModelDownloadState()
        startDownload(allowMobileData = true)
    }

    fun cancelMobileDataDownload() {
        _modelDownloadState.value = ModelDownloadState()
    }

    private fun startDownload(allowMobileData: Boolean) {
        viewModelScope.launch {
            try {
                val spec = recommendedSpec()
                when (localModelService.checkBeforeDownload(spec)) {
                    DownloadCheck.NOT_ENOUGH_SPACE -> {
                        _modelDownloadState.value = ModelDownloadState(
                            error = AiModelText.notEnoughSpace(localModelService.getLocalModelRequiredBytes(spec))
                        )
                        return@launch
                    }
                    DownloadCheck.NOT_ON_WIFI -> if (!allowMobileData) {
                        _modelDownloadState.value = ModelDownloadState(
                            askMobileData = true,
                            mobileDataMessage = AiModelText.mobileDataMessage(spec)
                        )
                        return@launch
                    }
                    DownloadCheck.READY -> Unit
                }
                _modelDownloadState.value = ModelDownloadState(isDownloading = true, progress = 0)
                val success = localModelService.downloadLocalModel(spec) { progress ->
                    _modelDownloadState.value = ModelDownloadState(
                        isDownloading = true,
                        progress = progress
                    )
                }
                
                if (success) {
                    _modelDownloadState.value = ModelDownloadState(
                        isDownloading = false,
                        progress = 100,
                        isComplete = true
                    )
                    // Answer 54A, second step: time it on the GPU and the CPU now that it is on the phone.
                    localModelService.startSpeedTest()
                } else {
                    _modelDownloadState.value = ModelDownloadState(
                        isDownloading = false,
                        progress = 0,
                        error = "Download failed. Please check your connection and try again."
                    )
                }
            } catch (e: Exception) {
                _modelDownloadState.value = ModelDownloadState(
                    isDownloading = false,
                    progress = 0,
                    error = e.message ?: "Unknown error occurred"
                )
            }
        }
    }

    fun retryDownload() {
        _modelDownloadState.value = ModelDownloadState()
        downloadModel()
    }

    fun completeOnboarding(holdingPeriod: HoldingPeriod) {
        viewModelScope.launch {
            settingsRepository.setHoldingPeriod(holdingPeriod)
            settingsRepository.setOnboardingCompleted(true)
        }
    }
}
