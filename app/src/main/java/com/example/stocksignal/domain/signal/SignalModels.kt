package com.example.stocksignal.domain.signal

import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.SignalReason
import java.time.Duration
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ModelScoreResult(
    val id: String,
    val score: Int,
    val reasons: List<SignalReason>
)

object RuleBasedSignalModel {

    /**
     * Scores [candles] with the seven rules. [bandHistory] is the stock's daily history (up to five years) that
     * the likely-range band and the unusual-move chip use; when it ends on the same bar as [candles], the
     * big-move rule measures today's move against that band, so its "N× usual" matches the chip. Without it
     * the band comes from [candles] themselves (EWMA when they span under a year).
     */
    fun compute(
        candles: List<PriceCandle>,
        range: ChartRange,
        holdingPeriod: com.example.stocksignal.data.settings.HoldingPeriod = com.example.stocksignal.data.settings.HoldingPeriod.MONTHS,
        bandHistory: List<PriceCandle>? = null
    ): ModelScoreResult? {
        if (candles.size < 20) return null
        val closes = candles.map { it.close }
        val volumes = candles.map { it.volume.toDouble() }
        val lastClose = closes.last()
        val prevClose = closes.getOrNull(closes.lastIndex - 1) ?: lastClose

        // Use IndicatorConfig for holding-period-aware indicator parameters
        val config = IndicatorConfig.forHoldingPeriod(holdingPeriod)

        val volumeZ = IndicatorCalculator.zScore(volumes, config.volumeZscoreWindow)
        val rsi = IndicatorCalculator.rsi(closes, config.rsiPeriod)
        val macd = IndicatorCalculator.macd(closes, config.macdFast, config.macdSlow, config.macdSignal)
        val bollinger = IndicatorCalculator.bollinger(closes, config.bbPeriod, config.bbStdDev)

        val reasons = mutableListOf<SignalReason>()
        val metricScores = mutableMapOf<String, Int>()

        // Use period-specific SMA periods from IndicatorConfig
        val fastPeriod = config.smaShortPeriod
        val slowPeriod = config.smaLongPeriod
        val fast = IndicatorCalculator.sma(closes, fastPeriod)
        val slow = IndicatorCalculator.sma(closes, slowPeriod)
        val prevFast = IndicatorCalculator.sma(closes.dropLast(1), fastPeriod)
        val prevSlow = IndicatorCalculator.sma(closes.dropLast(1), slowPeriod)
        if (fast != null && slow != null && prevFast != null && prevSlow != null) {
            var maScore = 0.0
            if (prevFast <= prevSlow && fast > slow) {
                val diffPct = ((fast - slow) / slow) * 100.0
                val strength = 30.0 + min(30.0, diffPct * 2)
                val volumeBoost = volumeBoost(volumeZ)
                maScore = min(60.0, strength + volumeBoost)
                reasons.add(
                    reason(
                        id = "ma_crossover_bull",
                        title = "Moving averages crossed up",
                        explanation = "The short-term average moved above the long-term average.",
                        impact = maScore,
                        model = "ma"
                    )
                )
            } else if (prevFast >= prevSlow && fast < slow) {
                val diffPct = ((slow - fast) / slow) * 100.0
                val strength = 30.0 + min(30.0, diffPct * 2)
                val volumeBoost = volumeBoost(volumeZ)
                maScore = -min(60.0, strength + volumeBoost)
                reasons.add(
                    reason(
                        id = "ma_crossover_bear",
                        title = "Moving averages crossed down",
                        explanation = "The short-term average moved below the long-term average.",
                        impact = maScore,
                        model = "ma"
                    )
                )
            }
            metricScores["ma"] = maScore.roundToInt().coerceIn(-100, 100)
        }

        if (rsi != null) {
            var rsiScore = 0.0
            if (rsi < 30) {
                val distance = 30.0 - rsi
                rsiScore = min(40.0, (distance / 15.0) * 40.0)
                reasons.add(
                    reason(
                        id = "rsi_oversold",
                        title = "RSI oversold",
                        explanation = "RSI ${rsi.roundToInt()} suggests the stock is oversold.",
                        impact = rsiScore,
                        model = "rsi"
                    )
                )
            } else if (rsi > 70) {
                val distance = rsi - 70.0
                rsiScore = -min(40.0, (distance / 15.0) * 40.0)
                reasons.add(
                    reason(
                        id = "rsi_overbought",
                        title = "RSI overbought",
                        explanation = "RSI ${rsi.roundToInt()} suggests the stock is overbought.",
                        impact = rsiScore,
                        model = "rsi"
                    )
                )
            }
            metricScores["rsi"] = rsiScore.roundToInt().coerceIn(-100, 100)
        }

        // On daily bars MACD and Bollinger count the other way round: in 20 years of daily data (forecast
        // lab, REPORT.md §3) their "bullish" readings were followed by weaker returns than their "bearish"
        // ones. Intraday bars were never tested, so they keep the textbook reading.
        val flipOnDailyBars = isDailyBars(candles)

        if (macd != null && macd.prevHistogram != null) {
            val macdDiff = macd.macd - macd.signal
            val momentumUp = macd.histogram > macd.prevHistogram
            val momentumDown = macd.histogram < macd.prevHistogram
            val magnitude = min(30.0, abs(macdDiff / lastClose) * 1000 + 5)
            var macdScore = 0.0
            if (macdDiff > 0 && momentumUp) {
                if (flipOnDailyBars) {
                    macdScore = -magnitude
                    reasons.add(
                        reason(
                            id = "macd_rising_fade",
                            title = "MACD rising",
                            explanation = "MACD is above its signal line and rising. In 20 years of daily data " +
                                "this was followed by slightly weaker returns, so it counts toward Sell.",
                            impact = macdScore,
                            model = "macd"
                        )
                    )
                } else {
                    macdScore = magnitude
                    reasons.add(
                        reason(
                            id = "macd_bull",
                            title = "MACD bullish cross",
                            explanation = "MACD is above its signal line and momentum is rising.",
                            impact = macdScore,
                            model = "macd"
                        )
                    )
                }
            } else if (macdDiff < 0 && momentumDown) {
                if (flipOnDailyBars) {
                    macdScore = magnitude
                    reasons.add(
                        reason(
                            id = "macd_falling_rebound",
                            title = "MACD falling",
                            explanation = "MACD is below its signal line and falling. In 20 years of daily data " +
                                "this was followed by slightly stronger returns, so it counts toward Buy.",
                            impact = macdScore,
                            model = "macd"
                        )
                    )
                } else {
                    macdScore = -magnitude
                    reasons.add(
                        reason(
                            id = "macd_bear",
                            title = "MACD bearish cross",
                            explanation = "MACD is below its signal line and momentum is falling.",
                            impact = macdScore,
                            model = "macd"
                        )
                    )
                }
            }
            metricScores["macd"] = macdScore.roundToInt().coerceIn(-100, 100)
        }

        if (bollinger != null) {
            var bbScore = 0.0
            val bbStrength = min(30.0, 15.0 + volumeBoost(volumeZ))
            if (lastClose > bollinger.upper) {
                if (flipOnDailyBars) {
                    bbScore = -bbStrength
                    reasons.add(
                        reason(
                            id = "bb_above_upper_fade",
                            title = "Closed above upper Bollinger band",
                            explanation = "Price closed above the upper band. In 20 years of daily data this " +
                                "was followed by weaker returns, so it counts toward Sell.",
                            impact = bbScore,
                            model = "bb"
                        )
                    )
                } else {
                    bbScore = bbStrength
                    reasons.add(
                        reason(
                            id = "bb_breakout_up",
                            title = "Bollinger band breakout",
                            explanation = "Price closed above the upper band, showing momentum.",
                            impact = bbScore,
                            model = "bb"
                        )
                    )
                }
            } else if (lastClose < bollinger.lower) {
                if (flipOnDailyBars) {
                    bbScore = bbStrength
                    reasons.add(
                        reason(
                            id = "bb_below_lower_rebound",
                            title = "Closed below lower Bollinger band",
                            explanation = "Price closed below the lower band. In 20 years of daily data this " +
                                "was followed by stronger returns, so it counts toward Buy.",
                            impact = bbScore,
                            model = "bb"
                        )
                    )
                } else {
                    bbScore = -bbStrength
                    reasons.add(
                        reason(
                            id = "bb_breakout_down",
                            title = "Bollinger band breakdown",
                            explanation = "Price closed below the lower band, showing weakness.",
                            impact = bbScore,
                            model = "bb"
                        )
                    )
                }
            }
            metricScores["bb"] = bbScore.roundToInt().coerceIn(-100, 100)
        }

        val priceChangePct = if (prevClose == 0.0) 0.0 else ((lastClose - prevClose) / prevClose) * 100.0
        if (volumeZ != null && abs(priceChangePct) >= 3.0 && volumeZ >= 2.0) {
            val rawImpact = abs(priceChangePct) * 2 + (volumeZ - 2.0) * 5
            val volMomentumScore = min(40.0, rawImpact) * if (priceChangePct > 0) 1 else -1
            reasons.add(
                reason(
                    id = "volume_momentum",
                    title = "Volume spike + price move",
                    explanation = "Volume spiked with a ${"%.1f".format(priceChangePct)}% move.",
                    impact = volMomentumScore,
                    model = "volume"
                )
            )
            metricScores["volume"] = volMomentumScore.roundToInt().coerceIn(-100, 100)
        }

        if (candles.size >= 21) {
            val previous = closes.dropLast(1).takeLast(20)
            val prevHigh = previous.maxOrNull()
            val prevLow = previous.minOrNull()
            var breakoutScore = 0.0
            if (prevHigh != null && lastClose > prevHigh && (volumeZ ?: 0.0) >= 1.5) {
                breakoutScore = min(35.0, 25.0 + max(0.0, (volumeZ ?: 0.0) - 1.5) * 5)
                reasons.add(
                    reason(
                        id = "breakout_up",
                        title = "Breakout above recent high",
                        explanation = "Price cleared the 20-day high with supportive volume.",
                        impact = breakoutScore,
                        model = "breakout"
                    )
                )
            } else if (prevLow != null && lastClose < prevLow && (volumeZ ?: 0.0) >= 1.5) {
                breakoutScore = -min(35.0, 25.0 + max(0.0, (volumeZ ?: 0.0) - 1.5) * 5)
                reasons.add(
                    reason(
                        id = "breakout_down",
                        title = "Breakdown below support",
                        explanation = "Price fell below the 20-day low with heavy volume.",
                        impact = breakoutScore,
                        model = "breakout"
                    )
                )
            }
            metricScores["breakout"] = breakoutScore.roundToInt().coerceIn(-100, 100)
        }

        // Big-move rule. On daily bars it measures today's move against the stock's usual daily size from
        // the likely-range band and counts the other way round: in the forecast lab's round 3
        // (PREREGISTRATION.md §4, 598 stocks never used before) this beat the textbook version by 0.7% a
        // year when followed stock by stock. Without enough daily history for a band it falls back to the
        // rolling z-score, still faded. Intraday bars keep the textbook reading.
        val returnWindow = config.rollingReturnZScoreWindow
        val bandSigma = if (flipOnDailyBars) {
            RangeBandCalculator.compute(bandCloses(candles, bandHistory), horizonDays = 1)?.lastDaySigma
        } else {
            null
        }
        val bandMultiple = if (bandSigma != null && bandSigma > 0.0 && prevClose > 0.0) ln(lastClose / prevClose) / bandSigma else null
        val returnZScore = bandMultiple
            ?: if (candles.size >= returnWindow + 1) IndicatorCalculator.rollingReturnZScore(closes, returnWindow) else null
        if (returnZScore != null) {
            val rawZScore = (returnZScore * 20.0).coerceIn(-60.0, 60.0)
            val zScoreImpact = if (flipOnDailyBars) -rawZScore else rawZScore
            reasons.add(
                if (flipOnDailyBars) {
                    reason(
                        id = "unusual_move_fade",
                        title = "Today's move vs its usual size",
                        explanation = (
                            if (bandMultiple != null) {
                                "Today's move was ${"%.1f".format(Locale.US, abs(returnZScore))}× this stock's usual daily size. "
                            } else {
                                "Today's return was ${"%.1f".format(Locale.US, abs(returnZScore))} standard deviations from recent returns. "
                            }
                            ) + "In 20 years of daily data big moves were followed by slight pullbacks, so up moves " +
                            "count toward Sell and down moves toward Buy.",
                        impact = zScoreImpact,
                        model = "zscore"
                    )
                } else {
                    reason(
                        id = "rolling_return_zscore",
                        title = "Rolling return anomaly",
                        explanation = "Latest rolling return z-score is ${"%.2f".format(returnZScore)}.",
                        impact = zScoreImpact,
                        model = "zscore"
                    )
                }
            )
            metricScores["zscore"] = zScoreImpact.roundToInt().coerceIn(-100, 100)
        }

        if (metricScores.isEmpty()) return null
        
        // Average score across all metrics
        val avgScore = metricScores.values.average().roundToInt()
        
        return ModelScoreResult(
            id = "unified",
            score = avgScore,
            reasons = reasons
        )
    }

    private fun maPeriodsForRange(range: ChartRange): Pair<Int, Int> {
        return when (range) {
            ChartRange.ONE_DAY -> 5 to 20
            ChartRange.FIVE_DAY, ChartRange.ONE_MONTH -> 20 to 50
            ChartRange.SIX_MONTH, ChartRange.ONE_YEAR, ChartRange.FIVE_YEAR -> 50 to 200
        }
    }

    /**
     * Daily closes for the band behind the big-move rule and the confidence: [bandHistory] when it is non-empty
     * and ends on the same bar as [candles], otherwise the closes of [candles].
     */
    internal fun bandCloses(candles: List<PriceCandle>, bandHistory: List<PriceCandle>?): List<Double> {
        val history = bandHistory?.takeIf { it.isNotEmpty() && candles.isNotEmpty() && it.last().time == candles.last().time }
        return (history ?: candles).map { it.close }
    }

    /** Gaps between candles of at least this many minutes (median) mean daily or longer bars. */
    internal const val DAILY_GAP_MINUTES = 12 * 60L

    /** True when the candles are daily or longer bars: the median gap between them is at least 12 hours. */
    internal fun isDailyBars(candles: List<PriceCandle>): Boolean {
        if (candles.size < 2) return false
        val gaps = candles.zipWithNext { a, b -> Duration.between(a.time, b.time).toMinutes() }.sorted()
        return gaps[gaps.size / 2] >= DAILY_GAP_MINUTES
    }

    private fun volumeBoost(volumeZ: Double?): Double {
        if (volumeZ == null) return 0.0
        return (volumeZ - 1.5).coerceIn(0.0, 1.5) * 8.0
    }

    private fun reason(
        id: String,
        title: String,
        explanation: String,
        impact: Double,
        model: String?
    ): SignalReason {
        return SignalReason(
            id = id,
            title = title,
            explanation = explanation,
            impactScore = impact.roundToInt(),
            model = model
        )
    }
}
