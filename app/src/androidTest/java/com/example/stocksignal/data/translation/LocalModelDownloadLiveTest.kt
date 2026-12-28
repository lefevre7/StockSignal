package com.example.stocksignal.data.translation

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.stocksignal.core.ExternalExecutionGate
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import com.example.stocksignal.ui.components.AiModelText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The owner's answer 62A: downloads one model through the app's own download code from where the app gets it (Hugging
 * Face for Gemma 4 E2B, this repo's Git LFS for the Bonsai models), checks it, then runs the speed test and one answer.
 * Opt-in, because it downloads 0.5–2.6 GB:
 * `-Pandroid.testInstrumentationRunnerArguments.aiModelDownload=bonsai-2-2b` (or `bonsai-2-4b`, `gemma-4-e2b`).
 * Logs lines tagged "AiModelDownload".
 */
@RunWith(AndroidJUnit4::class)
class LocalModelDownloadLiveTest {

    @Test
    fun downloadsChecksAndRunsTheModel() {
        val id = InstrumentationRegistry.getArguments().getString("aiModelDownload")
        assumeTrue("Set aiModelDownload to a model id to run this.", !id.isNullOrBlank())
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val service = LocalModelService(
                context, LiteRtLlmRuntimeFactory(), ExternalExecutionGate(), LocalModelCatalog(LocalModelSpec.ALL)
            )
            val spec = LocalModelSpec.ALL.first { it.id == id }
            val check = service.checkBeforeDownload(spec)
            log("${spec.label}: check before download $check; ${AiModelText.recommendationTitle(service.recommendModel())}")
            assertNotEquals(DownloadCheck.NOT_ENOUGH_SPACE, check)

            val started = SystemClock.elapsedRealtime()
            var lastLogged = -10
            val downloaded = service.downloadLocalModel(spec) { percent ->
                if (percent >= lastLogged + 10) {
                    lastLogged = percent
                    log("download $percent%")
                }
            }
            log("download ${if (downloaded) "ok" else "FAILED"} in ${(SystemClock.elapsedRealtime() - started) / 1000} s")
            assertTrue("the download and its size and SHA-256 check pass", downloaded)
            assertEquals(spec, service.getActiveModel())
            assertTrue(service.isLocalModelUsable())

            val speed = service.runSpeedTest()
            assertNotNull(speed)
            log(AiModelText.speedTestSummary(speed!!))

            val answer = service.generateLocalResponse(
                prompt = "Answer with one word: what color is a clear daytime sky?",
                temperature = 0f,
                topK = 1,
                maxOutputTokens = 16
            )
            service.releaseRuntime()
            log("answer: $answer")
            assertTrue("the model answers", !answer.isNullOrBlank())
        }
    }

    private fun log(message: String) {
        Log.i("AiModelDownload", message)
    }
}
