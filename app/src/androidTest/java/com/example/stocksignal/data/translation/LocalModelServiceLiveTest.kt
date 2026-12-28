package com.example.stocksignal.data.translation

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.stocksignal.core.ExternalExecutionGate
import com.example.stocksignal.ui.components.AiModelText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real on-device model (Gemma 4 E2B, Bonsai 2 4B or Bonsai 2 2B, whichever is on the device: push one with
 * `./gradlew pushAiModel -PaiModelPath=...` or download it in Settings); skipped when none is.
 */
@RunWith(AndroidJUnit4::class)
class LocalModelServiceLiveTest {

    private fun service(): LocalModelService {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return LocalModelService(context, LiteRtLlmRuntimeFactory(), ExternalExecutionGate(), LocalModelCatalog(LocalModelSpec.ALL))
    }

    @Test
    fun answersWithTheOnDeviceModel() {
        runBlocking {
            val service = service()
            assumeTrue("No AI model is on this device.", service.getActiveModel() != null && service.isLocalModelUsable())

            val answer = service.generateLocalResponse(
                prompt = "Answer with one word: what color is a clear daytime sky?",
                temperature = 0f,
                topK = 1,
                maxOutputTokens = 16
            )
            service.releaseRuntime()
            assertNotNull("The model should answer", answer)
            assertTrue("The answer should not be empty", answer!!.isNotBlank())
            Log.i(TAG, "${service.getLocalModelLabel()} answer: $answer")
        }
    }

    /** Answer 54A's second step on a real device: the benchmark runs, the memory is read, and a backend is chosen. */
    @Test
    fun speedTestTimesTheOnDeviceModel() {
        runBlocking {
            val service = service()
            assumeTrue("No AI model is on this device.", service.getActiveModel() != null && service.isLocalModelUsable())
            val device = service.readDeviceState()
            Log.i(TAG, "device: total ${device.totalMemoryMb} MB, free ${device.availableMemoryMb} MB, gpu ${device.gpuBlockedReason ?: "usable"}")
            Log.i(TAG, "recommended: ${AiModelText.recommendationTitle(service.recommendModel())}")

            val result = service.runSpeedTest()

            assertNotNull(result)
            Log.i(TAG, "${service.getLocalModelLabel()}: ${AiModelText.speedTestSummary(result!!)}")
            assertNotNull("one backend should work", result.chosen)
            val chosen = if (result.chosen == LlmBackend.GPU) result.gpu else result.cpu
            assertTrue("it reads the prompt", chosen!!.prefillTokensPerSecond > 0)
            assertTrue("it writes the answer", chosen.decodeTokensPerSecond > 0)
            assertTrue("the app's memory is read on Android", (chosen.peakMemoryMb ?: 0) > 0)
            assertEquals(result, service.getSpeedTestResult())
        }
    }

    private companion object {
        const val TAG = "LocalModelServiceLiveTest"
    }
}
