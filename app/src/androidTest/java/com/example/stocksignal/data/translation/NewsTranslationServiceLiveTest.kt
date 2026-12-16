package com.example.stocksignal.data.translation

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.stocksignal.core.ExternalExecutionGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real Gemma 4 E2B model when it is on the device (push it with
 * `./gradlew pushAiModel -PaiModelPath=...`); skipped otherwise.
 */
@RunWith(AndroidJUnit4::class)
class NewsTranslationServiceLiveTest {

    @Test
    fun answersWithTheOnDeviceModel() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val service = NewsTranslationService(
                context,
                LiteRtLlmRuntimeFactory(),
                ExternalExecutionGate(),
                LocalModelSpec.GEMMA_4_E2B
            )
            assumeTrue("Gemma 4 E2B is not on this device.", service.isLocalModelUsable())

            val answer = service.generateLocalResponse(
                prompt = "Answer with one word: what color is a clear daytime sky?",
                temperature = 0f,
                topK = 1,
                maxOutputTokens = 16
            )
            assertNotNull("The model should answer", answer)
            assertTrue("The answer should not be empty", answer!!.isNotBlank())
            Log.i("NewsTranslationServiceLiveTest", "Answer: $answer")
        }
    }
}
