package com.example.stocksignal.domain.signal

import com.example.stocksignal.data.settings.HoldingPeriod
import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class ScoringBarsTest {

    private val end = LocalDateTime.of(2026, 12, 14, 0, 0)

    private fun daily(days: Long): List<PriceCandle> =
        (days downTo 0).map { PriceCandle(end.minusDays(it), 1.0, 1.0, 1.0, 1.0, 1L) }

    private val intraday = (0 until 39).map { PriceCandle(end.withHour(9).plusMinutes(10L * it), 1.0, 1.0, 1.0, 1.0, 1L) }

    @Test
    fun `hours and days score the chart as given`() {
        for (period in listOf(HoldingPeriod.HOURS, HoldingPeriod.DAYS)) {
            assertFalse(ScoringBars.usesDailyBars(period))
            assertSame(intraday, ScoringBars.select(period, intraday, daily(400)))
            assertEquals(ChartRange.ONE_DAY, ScoringBars.scoringRange(period, ChartRange.ONE_DAY))
        }
    }

    @Test
    fun `weeks and months score the last six months of daily bars`() {
        for (period in listOf(HoldingPeriod.WEEKS, HoldingPeriod.MONTHS)) {
            assertTrue(ScoringBars.usesDailyBars(period))
            val picked = ScoringBars.select(period, intraday, daily(400))
            assertEquals(end, picked.last().time)
            assertEquals(end.minusMonths(6), picked.first().time)
            assertEquals(ChartRange.SIX_MONTH, ScoringBars.scoringRange(period, ChartRange.ONE_DAY))
            assertEquals(ChartRange.SIX_MONTH, ScoringBars.dailyFetchRange(period))
        }
    }

    @Test
    fun `years score the last five years of daily bars`() {
        val picked = ScoringBars.select(HoldingPeriod.YEARS, intraday, daily(2000))
        assertEquals(end.minusMonths(60), picked.first().time)
        assertEquals(ChartRange.FIVE_YEAR, ScoringBars.scoringRange(HoldingPeriod.YEARS, ChartRange.SIX_MONTH))
        assertEquals(ChartRange.FIVE_YEAR, ScoringBars.dailyFetchRange(HoldingPeriod.YEARS))
    }

    @Test
    fun `without daily bars the chart is scored so a score can still show`() {
        assertSame(intraday, ScoringBars.select(HoldingPeriod.MONTHS, intraday, emptyList()))
    }

    @Test
    fun `window coverage needs daily bars reaching back to the window start`() {
        assertTrue(ScoringBars.coversWindow(HoldingPeriod.MONTHS, daily(183)))
        assertTrue("a month short is close enough", ScoringBars.coversWindow(HoldingPeriod.MONTHS, daily(160)))
        assertFalse(ScoringBars.coversWindow(HoldingPeriod.MONTHS, daily(100)))
        assertFalse(ScoringBars.coversWindow(HoldingPeriod.YEARS, daily(400)))
        assertTrue(ScoringBars.coversWindow(HoldingPeriod.YEARS, daily(1900)))
        assertFalse("10-minute bars are never a daily window", ScoringBars.coversWindow(HoldingPeriod.MONTHS, intraday))
    }

    @Test
    fun `lastMonths keeps the bars from that many months before the last one`() {
        val bars = daily(400)
        val six = ScoringBars.lastMonths(bars, 6)
        assertEquals(end.minusMonths(6), six.first().time)
        assertEquals(bars.last(), six.last())
        assertEquals(31, ScoringBars.lastMonths(daily(30), 6).size)
        assertTrue(ScoringBars.lastMonths(emptyList(), 6).isEmpty())
    }
}
