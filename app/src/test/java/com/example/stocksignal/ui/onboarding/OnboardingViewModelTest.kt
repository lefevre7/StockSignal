package com.example.stocksignal.ui.onboarding

import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import com.example.stocksignal.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val localModelService = mockk<LocalModelService>().also {
        coEvery { it.checkBeforeDownload() } returns DownloadCheck.READY
    }

    @Test
    fun `isModelAlreadyAvailable reflects file existence`() {
        val file = File.createTempFile("stocksignal-model", ".litertlm")
        every { localModelService.getLocalModelFilePath() } returns file.absolutePath

        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        assertTrue(viewModel.isModelAlreadyAvailable())
        file.delete()
        assertFalse(viewModel.isModelAlreadyAvailable())
    }

    @Test
    fun `downloadModel completes on success and retry resets state`() = runTest(mainDispatcherRule.dispatcher) {
        every { localModelService.getLocalModelFilePath() } returns "/tmp/missing-model.litertlm"
        coEvery { localModelService.downloadLocalModel(any()) } answers {
            val progress = firstArg<(Int) -> Unit>()
            progress(25)
            progress(100)
            true
        }
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.downloadModel()
        advanceUntilIdle()
        assertEquals(ModelDownloadState(isDownloading = false, progress = 100, isComplete = true, error = null), viewModel.modelDownloadState.value)

        viewModel.retryDownload()
        advanceUntilIdle()
        assertTrue(viewModel.modelDownloadState.value.isComplete)
        coVerify(exactly = 2) { localModelService.downloadLocalModel(any()) }
    }

    @Test
    fun `downloadModel surfaces failure and exception messages`() = runTest(mainDispatcherRule.dispatcher) {
        every { localModelService.getLocalModelFilePath() } returns "/tmp/missing-model.litertlm"
        coEvery { localModelService.downloadLocalModel(any()) } returns false
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.downloadModel()
        advanceUntilIdle()
        assertEquals(
            "Download failed. Please check your connection and try again.",
            viewModel.modelDownloadState.value.error
        )

        coEvery { localModelService.downloadLocalModel(any()) } throws IllegalStateException("network down")
        viewModel.retryDownload()
        advanceUntilIdle()
        assertEquals("network down", viewModel.modelDownloadState.value.error)
    }

    @Test
    fun `off wi-fi the download waits for the user's choice`() = runTest(mainDispatcherRule.dispatcher) {
        every { localModelService.getLocalModelFilePath() } returns "/tmp/missing-model.litertlm"
        coEvery { localModelService.checkBeforeDownload() } returns DownloadCheck.NOT_ON_WIFI
        coEvery { localModelService.downloadLocalModel(any()) } returns true
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.downloadModel()
        advanceUntilIdle()
        assertEquals(ModelDownloadState(askMobileData = true), viewModel.modelDownloadState.value)
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any()) }

        viewModel.cancelMobileDataDownload()
        assertEquals(ModelDownloadState(), viewModel.modelDownloadState.value)

        viewModel.downloadModel()
        advanceUntilIdle()
        viewModel.downloadOnMobileData()
        advanceUntilIdle()
        assertTrue(viewModel.modelDownloadState.value.isComplete)
        assertFalse(viewModel.modelDownloadState.value.askMobileData)
        coVerify(exactly = 1) { localModelService.downloadLocalModel(any()) }
    }

    @Test
    fun `too little free space stops the download with the space it needs`() = runTest(mainDispatcherRule.dispatcher) {
        every { localModelService.getLocalModelFilePath() } returns "/tmp/missing-model.litertlm"
        coEvery { localModelService.checkBeforeDownload() } returns DownloadCheck.NOT_ENOUGH_SPACE
        every { localModelService.getLocalModelRequiredBytes() } returns 3_105_777_254L
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.downloadOnMobileData()
        advanceUntilIdle()

        assertEquals(
            ModelDownloadState(error = "Not enough free space: the AI model needs 3.1 GB free."),
            viewModel.modelDownloadState.value
        )
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any()) }
    }

    @Test
    fun `completeOnboarding persists holding period and completion`() = runTest(mainDispatcherRule.dispatcher) {
        every { localModelService.getLocalModelFilePath() } returns "/tmp/missing-model.litertlm"
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.completeOnboarding(HoldingPeriod.WEEKS)
        advanceUntilIdle()

        coVerify { settingsRepository.setHoldingPeriod(HoldingPeriod.WEEKS) }
        coVerify { settingsRepository.setOnboardingCompleted(true) }
    }
}
