package com.example.stocksignal.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import com.example.stocksignal.ui.components.AiModelText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ModelDownloadState(
    val isDownloading: Boolean = false,
    val progress: Int = 0,
    val isComplete: Boolean = false,
    val error: String? = null,
    /** Not on Wi-Fi: the screen asks before the download uses mobile data (answer 98). */
    val askMobileData: Boolean = false
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val localModelService: LocalModelService
) : ViewModel() {

    private val _modelDownloadState = MutableStateFlow(ModelDownloadState())
    val modelDownloadState: StateFlow<ModelDownloadState> = _modelDownloadState.asStateFlow()

    fun isModelAlreadyAvailable(): Boolean {
        // Check synchronously if model file exists
        return localModelService.getLocalModelFilePath().let { path ->
            java.io.File(path).exists()
        }
    }

    fun downloadModel() = startDownload(allowMobileData = false)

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
                when (localModelService.checkBeforeDownload()) {
                    DownloadCheck.NOT_ENOUGH_SPACE -> {
                        _modelDownloadState.value = ModelDownloadState(
                            error = AiModelText.notEnoughSpace(localModelService.getLocalModelRequiredBytes())
                        )
                        return@launch
                    }
                    DownloadCheck.NOT_ON_WIFI -> if (!allowMobileData) {
                        _modelDownloadState.value = ModelDownloadState(askMobileData = true)
                        return@launch
                    }
                    DownloadCheck.READY -> Unit
                }
                _modelDownloadState.value = ModelDownloadState(isDownloading = true, progress = 0)
                val success = localModelService.downloadLocalModel { progress ->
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
