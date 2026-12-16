package com.example.stocksignal.domain.signal

import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.SignalReason
import com.example.stocksignal.domain.model.SignalResult
import com.example.stocksignal.domain.model.SignalTier
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.roundToInt

object SignalEngine {

    /**
     * A Sell or Strong Sell shows only when at least this many of the seven rules point to Sell (a score
     * below zero); otherwise the score is held at [HELD_SELL_SCORE], the edge of Hold. Applies on every
     * holding period (the owner's answer 29B). Evidence: forecast lab `PREREGISTRATION.md` §6. On 598 stocks
     * never used before, followed a day late, it beat the unfiltered rating by +0.93% a year [+0.37, +1.72]
     * and cut Sells from 5.27 to 0.50 per stock per year; it was level with simply holding (+0.05%).
     */
    const val MIN_SELL_AGREEMENT = 3

    /** Where a held-back Sell lands: the most negative Hold score. */
    val HELD_SELL_SCORE: Int = SignalTier.NEUTRAL.minScore

    /**
     * The rule score for [candles]. [bandHistory] is the stock's daily history (up to five years) behind the
     * likely-range band; when it ends on the same bar as [candles], the big-move rule and the confidence's calm
     * part use that band, the same one the detail screen and the unusual-move chip show.
     */
    fun computeSignal(
        candles: List<PriceCandle>,
        range: ChartRange,
        holdingPeriod: com.example.stocksignal.data.settings.HoldingPeriod = com.example.stocksignal.data.settings.HoldingPeriod.MONTHS,
        generatedAt: LocalDateTime = LocalDateTime.now(),
        bandHistory: List<PriceCandle>? = null
    ): SignalResult? {
        if (candles.size < 5) return null
        val dailyRange = dailyRange(candles, bandHistory)

        val model = RuleBasedSignalModel.compute(candles, range, holdingPeriod, bandHistory) ?: return null
        
        // Get individual metric scores from the reasons
        val metricScores = mutableMapOf<String, Int>()
        model.reasons.forEach { reason ->
            reason.model?.let { metricName ->
                // Use the impact score as the metric score
                metricScores[metricName] = reason.impactScore
            }
        }
        
        if (metricScores.isEmpty()) return null

        return combine(metricScores, model.reasons, dailyRange, generatedAt)
    }

    /**
     * How far the price usually moves in a day, as a fraction of the price, for the "calm" part of the
     * confidence (the owner's answer 10B: band width in place of ATR). On daily bars it is half the width of
     * the likely-range band for the next day, from [bandHistory] when it ends on the same bar (the five years the
     * detail screen's band uses), otherwise from [candles] (shared GARCH, EWMA with under a year of bars); on
     * 10-minute bars, which have no daily band, or with under 61 daily closes, it is ATR(14) as a fraction of the
     * last close.
     */
    internal fun dailyRange(candles: List<PriceCandle>, bandHistory: List<PriceCandle>? = null): Double? =
        bandHalfWidth(candles, bandHistory) ?: atrPercent(candles)

    /**
     * Half the width of the next day's likely range, as a fraction of the price; null unless [candles] are daily
     * bars with a band. The band comes from [bandHistory] when it ends on the same bar as [candles].
     */
    internal fun bandHalfWidth(candles: List<PriceCandle>, bandHistory: List<PriceCandle>? = null): Double? {
        if (!RuleBasedSignalModel.isDailyBars(candles)) return null
        val band = RangeBandCalculator.compute(RuleBasedSignalModel.bandCloses(candles, bandHistory), horizonDays = 1)
            ?: return null
        return (band.highs.first() - band.lows.first()) / 2.0 / band.center
    }

    /**
     * Combines the fired rules' scores: the mode (two or more equal after rounding to 5) or else the average,
     * then holds back a Sell that too few rules agree with ([holdBackSell]).
     */
    internal fun combine(
        metricScores: Map<String, Int>,
        allReasons: List<SignalReason>,
        dailyRange: Double?,
        generatedAt: LocalDateTime
    ): SignalResult {
        val averageScore = metricScores.values.average().roundToInt()
        val modeScore = scoreMode(metricScores.values.toList())
        val combinedScore = (modeScore ?: averageScore).coerceIn(-100, 100)
        val score = holdBackSell(combinedScore, sellVotes(metricScores.values))

        val reasons = allReasons
            .sortedByDescending { abs(it.impactScore) }
            .take(3)

        val confidence = confidenceScore(
            averageScore = averageScore,
            modelScores = metricScores.values.toList(),
            dailyRange = dailyRange
        )

        return SignalResult(
            score = score,
            averageScore = averageScore.coerceIn(-100, 100),
            modeScore = modeScore?.coerceIn(-100, 100),
            confidence = confidence,
            reasons = reasons,
            modelScores = metricScores,
            generatedAt = generatedAt,
            sellHeldBack = score != combinedScore
        )
    }

    /** How many rules point to Sell: those whose score is below zero. */
    internal fun sellVotes(scores: Collection<Int>): Int = scores.count { it < 0 }

    /** A Sell-range score with fewer than [MIN_SELL_AGREEMENT] rules pointing to Sell becomes [HELD_SELL_SCORE]. */
    internal fun holdBackSell(score: Int, sellVotes: Int): Int =
        if (score <= SignalTier.SELL.maxScore && sellVotes < MIN_SELL_AGREEMENT) HELD_SELL_SCORE else score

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

    /** 50% the score's size, 40% how many rules agree with its sign, 10% calm ([dailyRange] against 5%). */
    private fun confidenceScore(
        averageScore: Int,
        modelScores: List<Int>,
        dailyRange: Double?
    ): Int {
        if (modelScores.isEmpty()) return 50
        val avgSign = scoreSign(averageScore)
        val agreement = modelScores.count { scoreSign(it) == avgSign }.toDouble() / modelScores.size
        val volNorm = ((dailyRange ?: 0.025) / 0.05).coerceIn(0.0, 1.0)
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

    private fun atrPercent(candles: List<PriceCandle>): Double? {
        val lastClose = candles.lastOrNull()?.close ?: return null
        if (lastClose <= 0.0) return null
        val atr = IndicatorCalculator.atr(candles, 14) ?: return null
        return atr / lastClose
    }

    private fun volatilityScale(atrPercent: Double?): Double {
        if (atrPercent == null) return 1.0
        return when {
            atrPercent < 0.002 -> 0.6
            atrPercent < 0.005 -> 0.8
            else -> 1.0
        }
    }
}
