package com.example.stocksignal.domain.signal

import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.SignalTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.roundToInt

class SignalEngineTest {

    @Test
    fun `aggregation uses average and mode with confidence formula`() {
        val returnWindow = IndicatorConfig.forHoldingPeriod(
            com.example.stocksignal.data.settings.HoldingPeriod.MONTHS
        ).rollingReturnZScoreWindow
        val candles = sampleCandles(returnWindow + 1)
        val signal = SignalEngine.computeSignal(candles, ChartRange.ONE_MONTH)
        assertNotNull(signal)
        val result = signal!!

        val model = RuleBasedSignalModel.compute(candles, ChartRange.ONE_MONTH)
        assertNotNull(model)
        
        // Extract metric scores from reasons
        val metricScores = mutableMapOf<String, Int>()
        model!!.reasons.forEach { reason ->
            reason.model?.let { metricName ->
                metricScores[metricName] = reason.impactScore
            }
        }
        
        val atr = IndicatorCalculator.atr(candles, 14)
        val lastClose = candles.last().close
        val atrPercent = if (atr != null && lastClose > 0) atr / lastClose else null
        
        val scores = metricScores.values.toList()
        val expectedAverage = scores.average().roundToInt()
        val expectedMode = scoreMode(scores)
        val expectedFinal = SignalEngine.holdBackSell(
            (expectedMode ?: expectedAverage).coerceIn(-100, 100),
            scores.count { it < 0 }
        )

        assertEquals(expectedAverage, result.averageScore)
        assertEquals(expectedMode, result.modeScore)
        assertEquals(expectedFinal, result.score)

        val expectedConfidence = confidenceScore(expectedAverage, scores, atrPercent)
        assertEquals(expectedConfidence, result.confidence)
    }

    private fun combined(vararg scores: Pair<String, Int>) = SignalEngine.combine(
        metricScores = mapOf(*scores),
        allReasons = emptyList(),
        dailyRange = 0.02,
        generatedAt = LocalDateTime.of(2026, 12, 15, 16, 0)
    )

    private fun dailyCandles(closes: List<Double>): List<PriceCandle> {
        val start = LocalDateTime.of(2025, 1, 1, 0, 0)
        return closes.mapIndexed { i, c -> PriceCandle(start.plusDays(i.toLong()), c, c * 1.01, c * 0.99, c, 1_000_000L) }
    }

    @Test
    fun `on daily bars the calm part of the confidence uses the band's 1-day width`() {
        val closes = List(200) { 100.0 * kotlin.math.exp(0.01 * kotlin.math.sin(it * 0.7)) }
        val candles = dailyCandles(closes)
        val band = requireNotNull(RangeBandCalculator.compute(closes, horizonDays = 1))
        val width = requireNotNull(SignalEngine.bandHalfWidth(candles))
        assertEquals((band.highs[0] - band.lows[0]) / 2 / band.center, width, 1e-12)
        assertEquals(RangeBandCalculator.Z_90 * band.nextDaySigma, width, 1e-3 * width)
        assertEquals(width, requireNotNull(SignalEngine.dailyRange(candles)), 0.0)
        val atr = requireNotNull(IndicatorCalculator.atr(candles, 14)) / closes.last()
        assertTrue("the band and ATR differ here", abs(width - atr) > 1e-4)
    }

    @Test
    fun `with the five-year history the calm part uses that history's band`() {
        val closes = List(600) { 100.0 * kotlin.math.exp(0.01 * kotlin.math.sin(it * 0.7) + 0.05 * kotlin.math.sin(it * 0.03)) }
        val history = dailyCandles(closes)
        val window = history.takeLast(126)
        val band = requireNotNull(RangeBandCalculator.compute(closes, horizonDays = 1))
        val width = requireNotNull(SignalEngine.bandHalfWidth(window, history))
        assertEquals((band.highs[0] - band.lows[0]) / 2 / band.center, width, 1e-12)
        assertEquals(width, requireNotNull(SignalEngine.dailyRange(window, history)), 0.0)
        assertTrue("the window alone gives another width", abs(width - requireNotNull(SignalEngine.bandHalfWidth(window))) > 1e-6)
        assertEquals(SignalEngine.bandHalfWidth(window), SignalEngine.bandHalfWidth(window, history.dropLast(1)))
    }

    @Test
    fun `fewer than 20 candles give no score`() {
        assertNull(SignalEngine.computeSignal(dailyCandles(List(10) { 100.0 + it }), ChartRange.SIX_MONTH))
    }

    @Test
    fun `10-minute bars and short daily histories keep ATR`() {
        val intraday = sampleCandles(40)
        assertNull(SignalEngine.bandHalfWidth(intraday))
        assertEquals(
            requireNotNull(IndicatorCalculator.atr(intraday, 14)) / intraday.last().close,
            requireNotNull(SignalEngine.dailyRange(intraday)),
            1e-12
        )
        val short = dailyCandles(List(40) { 100.0 + it % 3 })
        assertNull(SignalEngine.bandHalfWidth(short))
        assertEquals(
            requireNotNull(IndicatorCalculator.atr(short, 14)) / short.last().close,
            requireNotNull(SignalEngine.dailyRange(short)),
            1e-12
        )
    }

    @Test
    fun `a calmer stock gets a little more confidence`() {
        val at = LocalDateTime.of(2026, 12, 15, 16, 0)
        val calm = SignalEngine.combine(mapOf("ma" to 40, "rsi" to 40), emptyList(), dailyRange = 0.01, generatedAt = at)
        val jumpy = SignalEngine.combine(mapOf("ma" to 40, "rsi" to 40), emptyList(), dailyRange = 0.05, generatedAt = at)
        assertEquals(68, calm.confidence)
        assertEquals(60, jumpy.confidence)
    }

    @Test
    fun `a Sell that only one rule points to is held at Hold`() {
        val result = combined("zscore" to -60)
        assertEquals(-60, result.averageScore)
        assertEquals(SignalEngine.HELD_SELL_SCORE, result.score)
        assertEquals(-29, result.score)
        assertEquals(SignalTier.NEUTRAL, result.tier)
        assertTrue(result.sellHeldBack)
    }

    @Test
    fun `two rules pointing to Sell are still not enough`() {
        val strong = combined("zscore" to -60, "macd" to -60)
        assertEquals(-60, strong.modeScore)
        assertEquals(-29, strong.score)
        assertTrue(strong.sellHeldBack)
        val mixed = combined("zscore" to -60, "rsi" to -40, "ma" to 10)
        assertEquals(-30, mixed.averageScore)
        assertEquals(-29, mixed.score)
        assertTrue(mixed.sellHeldBack)
    }

    @Test
    fun `three rules pointing to Sell keep the Sell and the Strong Sell`() {
        val sell = combined("zscore" to -60, "macd" to -40, "bb" to -35)
        assertEquals(-45, sell.score)
        assertEquals(SignalTier.SELL, sell.tier)
        assertFalse(sell.sellHeldBack)
        val strong = combined("zscore" to -60, "macd" to -60, "bb" to -60)
        assertEquals(-60, strong.score)
        assertEquals(SignalTier.STRONG_SELL, strong.tier)
        assertFalse(strong.sellHeldBack)
    }

    @Test
    fun `Buy and Hold scores are never changed`() {
        val buy = combined("zscore" to 60)
        assertEquals(60, buy.score)
        assertEquals(SignalTier.STRONG_BUY, buy.tier)
        assertFalse(buy.sellHeldBack)
        val hold = combined("zscore" to -20)
        assertEquals(-20, hold.score)
        assertFalse(hold.sellHeldBack)
        val edge = combined("zscore" to -29)
        assertEquals(-29, edge.score)
        assertFalse(edge.sellHeldBack)
    }

    @Test
    fun `only scores below zero count as pointing to Sell`() {
        assertEquals(2, SignalEngine.sellVotes(listOf(-1, 0, 5, -60)))
        assertEquals(-29, SignalEngine.holdBackSell(-30, sellVotes = 2))
        assertEquals(-30, SignalEngine.holdBackSell(-30, sellVotes = 3))
        assertEquals(-100, SignalEngine.holdBackSell(-100, sellVotes = 7))
    }

    private fun sampleCandles(count: Int): List<PriceCandle> {
        val start = LocalDateTime.of(2024, 1, 1, 9, 30)
        return List(count) { index ->
            val base = 100.0 + (index % 2) * 0.4
            val close = base + if (index % 4 == 0) 0.1 else -0.1
            PriceCandle(
                time = start.plusMinutes(index.toLong()),
                open = close - 0.05,
                high = close + 0.15,
                low = close - 0.15,
                close = close,
                volume = 1_000L + (index * 3)
            )
        }
    }

    private fun scoreMode(scores: List<Int>): Int? {
        if (scores.isEmpty()) return null
        val buckets = scores.groupingBy { roundToNearestFive(it) }.eachCount()
        val maxCount = buckets.values.maxOrNull() ?: return null
        val topBuckets = buckets.filterValues { it == maxCount }.keys
        if (maxCount == 1 || topBuckets.size != 1) return null
        return topBuckets.first()
    }

    private fun roundToNearestFive(value: Int): Int {
        return (value / 5.0).roundToInt() * 5
    }

    private fun confidenceScore(
        averageScore: Int,
        modelScores: List<Int>,
        atrPercent: Double?
    ): Int {
        if (modelScores.isEmpty()) return 50
        val avgSign = scoreSign(averageScore)
        val agreement = modelScores.count { scoreSign(it) == avgSign }.toDouble() / modelScores.size
        val volNorm = ((atrPercent ?: 0.025) / 0.05).coerceIn(0.0, 1.0)
        val confidence = (
            0.5 * (abs(averageScore) / 100.0) +
                0.4 * agreement +
                0.1 * (1 - volNorm)
            ) * 100.0
        return confidence.roundToInt().coerceIn(0, 100)
    }

    private fun scoreSign(value: Int): Int {
        return when {
            value >= 5 -> 1
            value <= -5 -> -1
            else -> 0
        }
    }
}
