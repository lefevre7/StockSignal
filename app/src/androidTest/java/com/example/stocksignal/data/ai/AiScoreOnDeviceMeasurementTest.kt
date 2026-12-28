package com.example.stocksignal.data.ai

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.stocksignal.core.ExternalExecutionGate
import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.translation.LiteRtLlmRuntimeFactory
import com.example.stocksignal.data.translation.LocalModelCatalog
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelSpec
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.StockNewsItem
import com.example.stocksignal.domain.model.StockOverview
import com.example.stocksignal.ui.sampleSignalResult
import java.time.LocalDateTime
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The owner's check 74A (and 62A for every model): how big the AI score's prompt is, how long the model on the device
 * (Gemma 4 E2B, Bonsai 2 4B or Bonsai 2 2B) takes to score one stock with
 * thinking off and on, and (sampled from the computer over adb while this runs) how much memory the app uses.
 * Logs lines tagged "AiScoreMeasure"; it measures and doesn't judge, so only a missing model skips it.
 * Needs the model on the device (`./gradlew pushAiModel -PaiModelPath=...`).
 */
@RunWith(AndroidJUnit4::class)
class AiScoreOnDeviceMeasurementTest {

    @Test
    fun measuresPromptSizeAndScoringTime() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val service = LocalModelService(
                context, LiteRtLlmRuntimeFactory(), ExternalExecutionGate(), LocalModelCatalog(LocalModelSpec.ALL)
            )
            assumeTrue("No AI model is on this device.", service.getActiveModel() != null && service.isLocalModelUsable())
            log("model=${service.getLocalModelLabel()}")
            val scorer = AiSignalScorer(service, context)
            val candles = dailyCandles(120)
            val overview = overviewWithHeadlines("MEAS")
            val signal = sampleSignalResult()

            val prompt = scorer.buildPrompt("MEAS", candles, ChartRange.SIX_MONTH, HoldingPeriod.MONTHS, signal, overview)
            val lowMemoryPrompt = prompt.contains("News skipped (low memory)")
            log(
                "prompt chars=${prompt.length} estTokens=${(prompt.length / 1.8).toInt()} lowMemoryPrompt=$lowMemoryPrompt " +
                    "fitsWithAnswer=${prompt.length <= service.maxInputChars(AiSignalScorer.ANSWER_OUTPUT_TOKENS)} " +
                    "fitsWithThinking=${prompt.length <= service.maxInputChars(AiSignalScorer.THINKING_OUTPUT_TOKENS)}"
            )

            var started = SystemClock.elapsedRealtime()
            val warmUp = service.generateLocalResponse("Say OK.", temperature = 0f, topK = 1, maxOutputTokens = 4)
            log("load+first answer ms=${SystemClock.elapsedRealtime() - started} answer=${warmUp?.take(20)} backend=${service.getBackendStatus()}")

            // Different tickers, so the second score can't come from the scorer's cache.
            started = SystemClock.elapsedRealtime()
            val plain = scorer.score("MEAS", candles, ChartRange.SIX_MONTH, HoldingPeriod.MONTHS, signal, overview, enableThinking = false)
            log("thinking=off ms=${SystemClock.elapsedRealtime() - started} score=${plain?.score} confidence=${plain?.confidence} summaryChars=${plain?.summary?.length}")

            started = SystemClock.elapsedRealtime()
            val thought = scorer.score("MEAT", candles, ChartRange.SIX_MONTH, HoldingPeriod.MONTHS, signal, overviewWithHeadlines("MEAT"), enableThinking = true)
            log("thinking=on ms=${SystemClock.elapsedRealtime() - started} score=${thought?.score} confidence=${thought?.confidence} summaryChars=${thought?.summary?.length}")
            service.releaseRuntime()

            assertTrue(prompt.isNotBlank())
        }
    }

    private fun log(message: String) {
        Log.i("AiScoreMeasure", message)
    }

    /** Half a year of daily bars with a gentle wave, like a real stock's. */
    private fun dailyCandles(count: Int): List<PriceCandle> {
        val start = LocalDateTime.of(2026, 6, 1, 0, 0)
        return List(count) { i ->
            val close = 180.0 + 12 * sin(i / 9.0) + i * 0.15
            PriceCandle(start.plusDays(i.toLong()), close - 0.8, close + 1.6, close - 1.9, close, 40_000_000L + i * 50_000L)
        }
    }

    /** Ten headlines of typical length (the prompt takes at most 10). */
    private fun overviewWithHeadlines(symbol: String) = StockOverview(
        symbol = symbol,
        marketCap = 2_900_000_000_000.0,
        peRatio = 28.4,
        dividend = 0.52,
        week52High = 199.6,
        week52Low = 142.1,
        news = List(10) { i ->
            StockNewsItem(
                title = "Company $symbol reports quarterly results ahead of estimates as services revenue grows ${10 + i}% year over year",
                publishedAtText = "Dec ${i + 1}, 2026"
            )
        }
    )
}
