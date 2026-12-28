package com.example.stocksignal.ui.onboarding

import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.settings.SettingsRepository
import com.example.stocksignal.data.translation.AiModelAdvisor
import com.example.stocksignal.data.translation.DeviceState
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import com.example.stocksignal.data.translation.LocalModelSpec
import com.example.stocksignal.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)

    /** A phone like the owner's S21 FE, but with only 1.0 GB free: Gemma doesn't fit right now, so Bonsai 2 2B is recommended. */
    private val busyPhone = DeviceState(totalMemoryMb = 5_365, availableMemoryMb = 1_000, gpuBlockedReason = null)

    private val localModelService = mockk<LocalModelService>().also {
        coEvery { it.checkBeforeDownload(any()) } returns DownloadCheck.READY
        every { it.getModels() } returns LocalModelSpec.ALL
        every { it.getActiveModel() } returns null
        every { it.recommendModel() } returns AiModelAdvisor.recommend(busyPhone)
        every { it.startSpeedTest() } just runs
    }

    /** The recommendation is read on Dispatchers.IO, a real thread that advanceUntilIdle doesn't wait for. */
    private fun TestScope.waitUntil(timeoutMillis: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (!predicate() && System.nanoTime() < deadline) {
            advanceUntilIdle()
            Thread.sleep(10)
        }
        advanceUntilIdle()
    }

    private fun OnboardingViewModel.settled(): Boolean = modelDownloadState.value.let {
        it.isComplete || it.error != null || it.askMobileData
    }

    @Test
    fun `isModelAlreadyAvailable reflects a model on the phone`() {
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)
        assertFalse(viewModel.isModelAlreadyAvailable())
        every { localModelService.getActiveModel() } returns LocalModelSpec.BONSAI_2_4B
        assertTrue(viewModel.isModelAlreadyAvailable())
    }

    @Test
    fun `the download step shows the model recommended for this phone`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)
        waitUntil { viewModel.recommendedModel.value != null }

        val model = viewModel.recommendedModel.value!!
        assertEquals("bonsai-2-2b", model.id)
        assertEquals("Bonsai 2 2B", model.label)
        assertEquals("519 MB", model.downloadSize)
        assertEquals("Recommended for this phone right now: Bonsai 2 2B on the GPU", model.title)
        assertTrue(model.reason.startsWith("This phone has 5.2 GB of memory and a GPU the model can use."))
        assertTrue(model.note.endsWith("83% correct on our tests"))
    }

    @Test
    fun `downloadModel downloads the recommended model, starts the speed test, and retry resets state`() =
        runTest(mainDispatcherRule.dispatcher) {
            coEvery { localModelService.downloadLocalModel(LocalModelSpec.BONSAI_2_2B, any()) } answers {
                val progress = secondArg<(Int) -> Unit>()
                progress(25)
                progress(100)
                true
            }
            val viewModel = OnboardingViewModel(settingsRepository, localModelService)

            viewModel.downloadModel()
            waitUntil { viewModel.settled() }
            assertEquals(ModelDownloadState(isDownloading = false, progress = 100, isComplete = true, error = null), viewModel.modelDownloadState.value)
            verify(exactly = 1) { localModelService.startSpeedTest() }

            viewModel.retryDownload()
            waitUntil { viewModel.settled() }
            assertTrue(viewModel.modelDownloadState.value.isComplete)
            coVerify(exactly = 2) { localModelService.downloadLocalModel(LocalModelSpec.BONSAI_2_2B, any()) }
        }

    @Test
    fun `downloadModel surfaces failure and exception messages`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { localModelService.downloadLocalModel(any(), any()) } returns false
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.downloadModel()
        waitUntil { viewModel.settled() }
        assertEquals(
            "Download failed. Please check your connection and try again.",
            viewModel.modelDownloadState.value.error
        )

        coEvery { localModelService.downloadLocalModel(any(), any()) } throws IllegalStateException("network down")
        viewModel.retryDownload()
        waitUntil { viewModel.settled() }
        assertEquals("network down", viewModel.modelDownloadState.value.error)
        verify(exactly = 0) { localModelService.startSpeedTest() }
    }

    @Test
    fun `off wi-fi the download waits for the user's choice`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { localModelService.checkBeforeDownload(any()) } returns DownloadCheck.NOT_ON_WIFI
        coEvery { localModelService.downloadLocalModel(any(), any()) } returns true
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.downloadModel()
        waitUntil { viewModel.settled() }
        assertEquals(
            ModelDownloadState(
                askMobileData = true,
                mobileDataMessage = "Bonsai 2 2B is a 519 MB download. On mobile data it can use a lot of your data plan."
            ),
            viewModel.modelDownloadState.value
        )
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any(), any()) }

        viewModel.cancelMobileDataDownload()
        assertEquals(ModelDownloadState(), viewModel.modelDownloadState.value)

        viewModel.downloadModel()
        waitUntil { viewModel.settled() }
        viewModel.downloadOnMobileData()
        waitUntil { viewModel.modelDownloadState.value.isComplete }
        assertTrue(viewModel.modelDownloadState.value.isComplete)
        assertFalse(viewModel.modelDownloadState.value.askMobileData)
        assertNull(viewModel.modelDownloadState.value.mobileDataMessage)
        coVerify(exactly = 1) { localModelService.downloadLocalModel(any(), any()) }
    }

    @Test
    fun `too little free space stops the download with the space it needs`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { localModelService.checkBeforeDownload(any()) } returns DownloadCheck.NOT_ENOUGH_SPACE
        every { localModelService.getLocalModelRequiredBytes(any()) } returns 3_105_777_254L
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.downloadOnMobileData()
        waitUntil { viewModel.settled() }

        assertEquals(
            ModelDownloadState(error = "Not enough free space: the AI model needs 3.1 GB free."),
            viewModel.modelDownloadState.value
        )
        coVerify(exactly = 0) { localModelService.downloadLocalModel(any(), any()) }
    }

    @Test
    fun `completeOnboarding persists holding period and completion`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = OnboardingViewModel(settingsRepository, localModelService)

        viewModel.completeOnboarding(HoldingPeriod.WEEKS)
        advanceUntilIdle()

        coVerify { settingsRepository.setHoldingPeriod(HoldingPeriod.WEEKS) }
        coVerify { settingsRepository.setOnboardingCompleted(true) }
    }
}
