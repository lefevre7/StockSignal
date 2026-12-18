package com.example.stocksignal.data.ai

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.StockNewsItem
import com.example.stocksignal.domain.model.StockOverview
import com.example.stocksignal.domain.signal.ScoringBars
import com.example.stocksignal.domain.signal.SignalEngine
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The forecast lab's AI-prompt bench (owner's answer 103, 2026-12-17): builds the app's exact rule score and AI prompt
 * for real stock-days, so prompt versions can be compared on Gemma 4 E2B on the computer. Skipped unless both
 * environment variables are set:
 *   PROMPT_BENCH_CASES  forecast-lab/results/prompt_bench/cases.json (from scripts/prompt_bench_cases.py), or a folder of
 *                       cases_NN.json files (scripts/predict16_cases.py), which keeps each file small enough to read
 *   PROMPT_BENCH_OUT    where to write prompts.json, or with a folder of cases, the folder for prompts_NN.json
 * Each case is scored as the app scores the Months holding period: the last 6 months of daily bars, with the band
 * history (up to 5 years) for the big-move rule; the prompt is AiSignalScorer.buildPrompt with ample memory.
 */
class AiPromptBenchExportTest {

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        every { Log.v(any(), any()) } returns 0
        every { Log.isLoggable(any(), any()) } returns false
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun exportsPromptsForTheLabBench() {
        val casesPath = System.getenv("PROMPT_BENCH_CASES")
        val outPath = System.getenv("PROMPT_BENCH_OUT")
        assumeTrue("Set PROMPT_BENCH_CASES and PROMPT_BENCH_OUT to export prompts.", casesPath != null && outPath != null)

        val scorer = AiSignalScorer(mockk<LocalModelService>(), ampleMemoryContext())
        val input = File(casesPath!!)
        if (input.isDirectory) {
            val outDir = File(outPath!!).apply { mkdirs() }
            input.listFiles { f -> f.name.startsWith("cases_") && f.name.endsWith(".json") }!!.sorted().forEach { file ->
                File(outDir, file.name.replace("cases_", "prompts_")).writeText(export(scorer, JSONArray(file.readText())).toString())
            }
        } else {
            File(outPath!!).writeText(export(scorer, JSONArray(input.readText())).toString())
        }
    }

    private fun export(scorer: AiSignalScorer, cases: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val daily = candles(case.getJSONArray("candles"))
            val scored = ScoringBars.lastMonths(daily, ScoringBars.windowMonths(HoldingPeriod.MONTHS))
            val asOf = LocalDate.parse(case.getString("asOf")).atTime(16, 0)
            val rule = SignalEngine.computeSignal(scored, ChartRange.SIX_MONTH, HoldingPeriod.MONTHS, asOf, daily) ?: continue
            val news = case.getJSONArray("headlines").let { items ->
                List(items.length()) { j ->
                    items.getJSONObject(j).let { StockNewsItem(title = it.getString("title"), publishedAtText = it.getString("date")) }
                }
            }
            val overview = StockOverview(
                symbol = case.getString("ticker"),
                week52High = case.getDouble("week52High"),
                week52Low = case.getDouble("week52Low"),
                news = news
            )
            val prompt = scorer.buildPrompt(case.getString("ticker"), scored, ChartRange.SIX_MONTH, HoldingPeriod.MONTHS, rule, overview)
            out.put(
                JSONObject()
                    .put("id", case.getString("id"))
                    .put("ticker", case.getString("ticker"))
                    .put("asOf", case.getString("asOf"))
                    .put("ruleScore", rule.score)
                    .put("ruleConfidence", rule.confidence)
                    .put("sellHeldBack", rule.sellHeldBack)
                    .put("prompt", prompt)
            )
        }
        return out
    }

    private fun candles(rows: JSONArray): List<PriceCandle> = List(rows.length()) { i ->
        val r = rows.getJSONArray(i)
        PriceCandle(LocalDate.parse(r.getString(0)).atStartOfDay(), r.getDouble(1), r.getDouble(2), r.getDouble(3), r.getDouble(4), r.getLong(5))
    }

    /** buildPrompt drops news and most bars when memory is low; the bench measures the normal prompt. */
    private fun ampleMemoryContext(): Context {
        val context = mockk<Context>()
        val activityManager = mockk<ActivityManager>()
        every { context.getSystemService(Context.ACTIVITY_SERVICE) } returns activityManager
        every { activityManager.getMemoryInfo(any()) } answers {
            (it.invocation.args[0] as ActivityManager.MemoryInfo).apply {
                availMem = 2_000L * 1024 * 1024
                totalMem = 4_000L * 1024 * 1024
                lowMemory = false
            }
        }
        return context
    }
}
