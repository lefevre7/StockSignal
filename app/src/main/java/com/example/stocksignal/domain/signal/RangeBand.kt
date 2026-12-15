package com.example.stocksignal.domain.signal

import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.domain.model.PriceCandle
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/** Which model produced a [RangeBand]. */
enum class BandMethod {
    /** Shared-parameter GARCH(1,1): used with at least a year of daily history. */
    GARCH,

    /** RiskMetrics EWMA: used with 60 days to a year of daily history. */
    EWMA
}

/**
 * The likely range of a stock's price over the next [horizonDays] trading days: the 10th to 90th
 * percentile ("8 in 10 chance"), centred on [center] with no drift.
 *
 * [lows] and [highs] hold the range after each day 1..[horizonDays], for drawing the chart's cone;
 * [low] and [high] are the range at the horizon. [nextDaySigma] is the forecast standard deviation of
 * the next day's log return; [lastDaySigma] is the forecast of the last bar's return, made at the close
 * before it (null when the history is too short to have one).
 */
data class RangeBand(
    val method: BandMethod,
    val horizonDays: Int,
    val center: Double,
    val lows: List<Double>,
    val highs: List<Double>,
    val nextDaySigma: Double,
    val lastDaySigma: Double?
) {
    val low: Double get() = lows.last()
    val high: Double get() = highs.last()
}

/**
 * A move of [multiple] times the stock's usual daily move ([usualPercent], one standard deviation),
 * flagged when [multiple] is at least [RangeBandCalculator.UNUSUAL_MULTIPLE].
 */
data class UnusualMove(
    val changePercent: Double,
    val multiple: Double,
    val usualPercent: Double
)

/**
 * Likely-range band and unusual-move flag from daily closes.
 *
 * Tested in `~/AndroidStudioProjects/forecast-lab` (REPORT.md §3): with these fixed constants the band
 * held 84% of outcomes inside its 80% range at 1 to 63 trading days over 2005-2026 on 22 US tickers,
 * and a move over 3x the usual daily size happened about 3 times per stock per year. Golden values in
 * the unit tests come from the lab's Python copy of this code (`scripts/app_band_reference.py`).
 */
object RangeBandCalculator {
    /** Shared GARCH(1,1) weights: the medians of per-stock fits on 22 US tickers, 2011-2026. */
    const val ALPHA = 0.088
    const val BETA = 0.887

    /** RiskMetrics EWMA decay, used when there is less than a year of history. */
    const val EWMA_LAMBDA = 0.94

    /** The GARCH band reverts to the stock's own variance over up to this many daily returns (5 years). */
    const val LEVEL_DAYS = 1260

    /** About a year of daily returns: below this the band falls back to EWMA. */
    const val MIN_GARCH_RETURNS = 250

    /** Below this many daily returns there is no band. Also the EWMA seed window. */
    const val MIN_EWMA_RETURNS = 60

    /** 90th percentile of the standard normal: the band runs from -Z_90 to +Z_90 standard deviations. */
    const val Z_90 = 1.2815515655446004

    /** A move at least this many times the usual daily size is flagged as unusual. */
    const val UNUSUAL_MULTIPLE = 3.0

    /** Band horizon in trading days for the user's holding period. */
    fun horizonDays(period: HoldingPeriod): Int = when (period) {
        HoldingPeriod.HOURS, HoldingPeriod.DAYS -> 5
        HoldingPeriod.WEEKS -> 21
        HoldingPeriod.MONTHS, HoldingPeriod.YEARS -> 63
    }

    /**
     * Band over [horizonDays] trading days from daily closes (oldest first), centred on [center]
     * (default: the last close). Returns null with fewer than [MIN_EWMA_RETURNS] usable returns or a
     * non-positive horizon or centre.
     */
    fun compute(dailyCloses: List<Double>, horizonDays: Int, center: Double? = null): RangeBand? {
        if (horizonDays <= 0) return null
        val returns = logReturns(dailyCloses)
        val forecast = when {
            returns.size >= MIN_GARCH_RETURNS -> garch(returns)
            returns.size >= MIN_EWMA_RETURNS -> ewma(returns)
            else -> return null
        }
        val mid = center ?: dailyCloses.last()
        if (mid <= 0.0) return null
        val lows = ArrayList<Double>(horizonDays)
        val highs = ArrayList<Double>(horizonDays)
        for (day in 1..horizonDays) {
            val sd = sqrt(cumulativeVariance(forecast, day))
            lows.add(mid * exp(-Z_90 * sd))
            highs.add(mid * exp(Z_90 * sd))
        }
        return RangeBand(
            method = forecast.method,
            horizonDays = horizonDays,
            center = mid,
            lows = lows,
            highs = highs,
            nextDaySigma = sqrt(forecast.nextVariance),
            lastDaySigma = forecast.lastVariance?.let { sqrt(it) }
        )
    }

    /**
     * The latest price's move against the band's usual daily size. If the daily series already ends on
     * [latestDate], the move is measured from the bar before it, against the forecast made at that
     * close; otherwise from the last daily close, against the next-day forecast. Returns null unless the
     * move is at least [UNUSUAL_MULTIPLE] times the usual size.
     */
    fun unusualMove(
        dailyCandles: List<PriceCandle>,
        band: RangeBand,
        latestPrice: Double,
        latestDate: LocalDate
    ): UnusualMove? {
        if (dailyCandles.size < 2 || latestPrice <= 0.0) return null
        val lastIsLatest = dailyCandles.last().time.toLocalDate() == latestDate
        val previousClose = if (lastIsLatest) dailyCandles[dailyCandles.size - 2].close else dailyCandles.last().close
        val sigma = (if (lastIsLatest) band.lastDaySigma else band.nextDaySigma) ?: return null
        if (sigma <= 0.0 || previousClose <= 0.0) return null
        val multiple = abs(ln(latestPrice / previousClose)) / sigma
        if (multiple < UNUSUAL_MULTIPLE) return null
        return UnusualMove(
            changePercent = (latestPrice / previousClose - 1.0) * 100.0,
            multiple = multiple,
            usualPercent = (exp(sigma) - 1.0) * 100.0
        )
    }

    /**
     * The unusual move of [latest] (the newest bar a screen has, daily or intraday) against the band from
     * [dailyCandles]. The band's daily sizes don't depend on its horizon or centre, so this is the same flag the
     * stock detail screen shows for the same bars.
     */
    fun latestUnusualMove(dailyCandles: List<PriceCandle>, latest: PriceCandle?): UnusualMove? {
        if (latest == null) return null
        val band = compute(dailyCandles.map { it.close }, horizonDays = 1) ?: return null
        return unusualMove(dailyCandles, band, latest.close, latest.time.toLocalDate())
    }

    internal class Forecast(
        val method: BandMethod,
        val level: Double,
        val nextVariance: Double,
        val lastVariance: Double?
    )

    /** Log returns of consecutive positive closes; pairs with a non-positive close are skipped. */
    internal fun logReturns(closes: List<Double>): List<Double> {
        val out = ArrayList<Double>(maxOf(0, closes.size - 1))
        for (i in 1 until closes.size) {
            val prev = closes[i - 1]
            val cur = closes[i]
            if (prev > 0.0 && cur > 0.0) out.add(ln(cur / prev))
        }
        return out
    }

    /**
     * GARCH(1,1) with fixed [ALPHA] and [BETA], reverting to the sample variance of the last
     * [LEVEL_DAYS] returns (variance targeting), run over that window starting from the level.
     */
    internal fun garch(returns: List<Double>): Forecast {
        val window = returns.takeLast(LEVEL_DAYS)
        val level = sampleVariance(window)
        var variance = level
        var before = level
        for (r in window) {
            before = variance
            variance = (1.0 - ALPHA - BETA) * level + ALPHA * r * r + BETA * variance
        }
        return Forecast(BandMethod.GARCH, level, variance, before)
    }

    /** EWMA seeded with the variance of the first [MIN_EWMA_RETURNS] returns, then updated with the rest. */
    internal fun ewma(returns: List<Double>): Forecast {
        var variance = populationVariance(returns.subList(0, MIN_EWMA_RETURNS))
        var before: Double? = null
        for (k in MIN_EWMA_RETURNS until returns.size) {
            before = variance
            variance = EWMA_LAMBDA * variance + (1.0 - EWMA_LAMBDA) * returns[k] * returns[k]
        }
        return Forecast(BandMethod.EWMA, variance, variance, before)
    }

    /** Variance of the summed log returns over the next [days] days. */
    internal fun cumulativeVariance(forecast: Forecast, days: Int): Double {
        if (forecast.method == BandMethod.EWMA) return days * forecast.nextVariance
        val persistence = ALPHA + BETA
        val decaySum = (1.0 - persistence.pow(days)) / (1.0 - persistence)
        return days * forecast.level + decaySum * (forecast.nextVariance - forecast.level)
    }

    private fun sampleVariance(values: List<Double>): Double {
        val mean = values.average()
        return values.sumOf { (it - mean) * (it - mean) } / (values.size - 1)
    }

    private fun populationVariance(values: List<Double>): Double {
        val mean = values.average()
        return values.sumOf { (it - mean) * (it - mean) } / values.size
    }
}
