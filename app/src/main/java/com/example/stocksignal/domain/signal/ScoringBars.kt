package com.example.stocksignal.domain.signal

import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle

/**
 * Which bars the Buy/Sell score uses (the owner's answer 11A, 2026-12-15). Hours and Days score the
 * intraday series they are given. Weeks, Months and Years always score daily bars, whatever chart is on
 * screen: the last 6 months for Weeks and Months, the last 5 years for Years. The rule flips and the faded
 * big-move rule were tested on daily bars only, so this makes them apply on every screen.
 */
object ScoringBars {

    /** True for the holding periods that score daily bars. */
    fun usesDailyBars(period: HoldingPeriod): Boolean = !IndicatorConfig.useIntradayData(period)

    /** Months of daily bars scored for a daily-bar holding period. */
    fun windowMonths(period: HoldingPeriod): Long = if (period == HoldingPeriod.YEARS) 60L else 6L

    /** The daily range to fetch when the bars at hand don't cover the window. */
    fun dailyFetchRange(period: HoldingPeriod): ChartRange =
        if (period == HoldingPeriod.YEARS) ChartRange.FIVE_YEAR else ChartRange.SIX_MONTH

    /** The range that names what was scored (AI prompt, cache key, "Signal for …" label). */
    fun scoringRange(period: HoldingPeriod, chartRange: ChartRange): ChartRange =
        if (usesDailyBars(period)) dailyFetchRange(period) else chartRange

    /** True when [candles] are daily bars reaching back (within a month) to the start of the window. */
    fun coversWindow(period: HoldingPeriod, candles: List<PriceCandle>): Boolean {
        if (!RuleBasedSignalModel.isDailyBars(candles)) return false
        val needed = candles.last().time.minusMonths(windowMonths(period) - 1)
        return !candles.first().time.isAfter(needed)
    }

    /**
     * Bars to score. For a daily-bar holding period: [daily] cut to the window ending on its last bar; if
     * there are no daily bars, [chart] so a score can still be shown. Otherwise [chart] as given.
     */
    fun select(period: HoldingPeriod, chart: List<PriceCandle>, daily: List<PriceCandle>): List<PriceCandle> {
        if (!usesDailyBars(period) || daily.isEmpty()) return chart
        return lastMonths(daily, windowMonths(period))
    }

    /** The bars of [daily] from [months] before its last bar onward (all of them if it is shorter). */
    fun lastMonths(daily: List<PriceCandle>, months: Long): List<PriceCandle> {
        if (daily.isEmpty()) return daily
        val start = daily.last().time.minusMonths(months)
        return daily.filter { !it.time.isBefore(start) }
    }
}
