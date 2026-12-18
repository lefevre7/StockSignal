package com.example.stocksignal.domain.signal

import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.model.PriceCandle
import com.example.stocksignal.domain.model.SignalReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class RuleBasedSignalModelTest {

    private val start = LocalDateTime.of(2026, 1, 5, 0, 0)

    /** 59 quiet closes around 100, then one jump to [last]. */
    private fun candles(last: Double, daily: Boolean): List<PriceCandle> {
        val closes = List(59) { 100.0 + 0.2 * (it % 2) } + last
        return closes.mapIndexed { i, c ->
            val time = if (daily) start.plusDays(i.toLong()) else start.plusMinutes(10L * i)
            PriceCandle(time, c, c + 0.1, c - 0.1, c, 1_000_000L)
        }
    }

    private fun reasons(last: Double, daily: Boolean): Map<String, SignalReason> =
        requireNotNull(RuleBasedSignalModel.compute(candles(last, daily), ChartRange.SIX_MONTH)).reasons.associateBy { it.id }

    @Test
    fun `daily bars read a jump up as MACD and Bollinger counting toward Sell`() {
        val daily = reasons(110.0, daily = true)
        assertTrue(daily.getValue("macd_rising_fade").impactScore < 0)
        assertTrue(daily.getValue("bb_above_upper_fade").impactScore < 0)
        assertFalse(daily.containsKey("macd_bull"))
        assertFalse(daily.containsKey("bb_breakout_up"))
        assertTrue(daily.getValue("bb_above_upper_fade").explanation.contains("counts toward Sell"))
    }

    @Test
    fun `intraday bars keep the textbook reading of a jump up`() {
        val intraday = reasons(110.0, daily = false)
        assertTrue(intraday.getValue("macd_bull").impactScore > 0)
        assertTrue(intraday.getValue("bb_breakout_up").impactScore > 0)
        assertFalse(intraday.containsKey("macd_rising_fade"))
    }

    @Test
    fun `daily bars read a drop as MACD and Bollinger counting toward Buy`() {
        val daily = reasons(90.0, daily = true)
        assertTrue(daily.getValue("macd_falling_rebound").impactScore > 0)
        assertTrue(daily.getValue("bb_below_lower_rebound").impactScore > 0)
        assertTrue(daily.getValue("bb_below_lower_rebound").explanation.contains("counts toward Buy"))
        val intraday = reasons(90.0, daily = false)
        assertTrue(intraday.getValue("macd_bear").impactScore < 0)
        assertTrue(intraday.getValue("bb_breakout_down").impactScore < 0)
    }

    @Test
    fun `flipping changes the sign, not the size`() {
        val daily = reasons(110.0, daily = true)
        val intraday = reasons(110.0, daily = false)
        assertEquals(-intraday.getValue("macd_bull").impactScore, daily.getValue("macd_rising_fade").impactScore)
        assertEquals(-intraday.getValue("bb_breakout_up").impactScore, daily.getValue("bb_above_upper_fade").impactScore)
        val down = reasons(90.0, daily = true)
        val downIntraday = reasons(90.0, daily = false)
        assertEquals(-downIntraday.getValue("macd_bear").impactScore, down.getValue("macd_falling_rebound").impactScore)
        assertEquals(-downIntraday.getValue("bb_breakout_down").impactScore, down.getValue("bb_below_lower_rebound").impactScore)
    }

    @Test
    fun `RSI keeps its direction on daily bars`() {
        // A steady slide pushes RSI below 30; on daily bars it still counts toward Buy (oversold).
        val closes = List(60) { 100.0 - 0.5 * it }
        val candles = closes.mapIndexed { i, c -> PriceCandle(start.plusDays(i.toLong()), c, c, c, c, 1_000L) }
        val rsi = requireNotNull(RuleBasedSignalModel.compute(candles, ChartRange.SIX_MONTH)).reasons.first { it.id == "rsi_oversold" }
        assertTrue(rsi.impactScore > 0)
    }

    private fun dailyCandles(closes: List<Double>) =
        closes.mapIndexed { i, c -> PriceCandle(start.plusDays(i.toLong()), c, c + 0.1, c - 0.1, c, 1_000_000L) }

    private fun bigMove(candles: List<PriceCandle>): SignalReason =
        requireNotNull(RuleBasedSignalModel.compute(candles, ChartRange.SIX_MONTH)).reasons.first { it.model == "zscore" }

    @Test
    fun `daily bars fade a big move measured against the band`() {
        val quiet = List(120) { 100.0 * kotlin.math.exp(0.01 * kotlin.math.sin(it * 0.7)) }
        val up = bigMove(dailyCandles(quiet + quiet.last() * 1.08))
        assertEquals("unusual_move_fade", up.id)
        assertTrue("a big up day counts toward Sell", up.impactScore < 0)
        assertTrue(up.explanation.contains("usual daily size"))
        val down = bigMove(dailyCandles(quiet + quiet.last() * 0.92))
        assertTrue("a big down day counts toward Buy", down.impactScore > 0)
        assertEquals(-60, up.impactScore)
    }

    @Test
    fun `big-move reasons use a decimal point on any phone language, like the chip`() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val quiet = List(120) { 100.0 * kotlin.math.exp(0.01 * kotlin.math.sin(it * 0.7)) }
            val band = bigMove(dailyCandles(quiet + quiet.last() * 1.08))
            assertTrue(band.explanation, Regex("was \\d+\\.\\d× this stock").containsMatchIn(band.explanation))
            val rolling = bigMove(dailyCandles(List(40) { 100.0 + 0.3 * (it % 3) } + 106.0))
            assertTrue(rolling.explanation, Regex("was \\d+\\.\\d standard deviations").containsMatchIn(rolling.explanation))
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }

    @Test
    fun `short daily history falls back to the rolling z-score, still faded`() {
        val closes = List(40) { 100.0 + 0.3 * (it % 3) } + 106.0
        val move = bigMove(dailyCandles(closes))
        assertEquals("unusual_move_fade", move.id)
        assertTrue(move.explanation.contains("standard deviations"))
        assertTrue(move.impactScore < 0)
    }

    @Test
    fun `intraday bars keep the textbook big-day rule`() {
        val move = bigMove(candles(110.0, daily = false))
        assertEquals("rolling_return_zscore", move.id)
        assertTrue(move.impactScore > 0)
    }

    @Test
    fun `unusable band falls back to the rolling z-score`() {
        // Flat prices: the band's daily size is zero.
        assertEquals(0, bigMove(dailyCandles(List(100) { 50.0 })).impactScore)
        // A zero close just before the last bar: no move against the band can be measured.
        val closes = List(100) { 100.0 * kotlin.math.exp(0.01 * kotlin.math.sin(it * 0.7)) }.toMutableList()
        closes[closes.size - 2] = 0.0
        assertEquals("unusual_move_fade", bigMove(dailyCandles(closes)).id)
        assertTrue(bigMove(dailyCandles(closes)).explanation.contains("standard deviations"))
    }

    @Test
    fun `the big-move rule uses the five-year band when the history ends on the scored bar`() {
        // A long calm stretch, then a jumpy half-year: the 6-month window alone sees a bigger usual size.
        val calm = List(700) { 100.0 * kotlin.math.exp(0.004 * kotlin.math.sin(it * 0.7)) }
        val jumpy = List(125) { calm.last() * kotlin.math.exp(0.03 * kotlin.math.sin(it * 1.3)) }
        val history = dailyCandles(calm + jumpy + jumpy.last() * 1.05)
        val window = history.takeLast(126)

        val withHistory = requireNotNull(
            RuleBasedSignalModel.compute(window, ChartRange.SIX_MONTH, bandHistory = history)
        ).reasons.first { it.model == "zscore" }
        val sigma = requireNotNull(RangeBandCalculator.compute(history.map { it.close }, horizonDays = 1)?.lastDaySigma)
        val multiple = kotlin.math.ln(history.last().close / history[history.size - 2].close) / sigma
        assertEquals("unusual_move_fade", withHistory.id)
        assertEquals(kotlin.math.round(-(multiple * 20.0).coerceIn(-60.0, 60.0)).toInt(), withHistory.impactScore)
        assertTrue(withHistory.explanation.contains("%.1f".format(kotlin.math.abs(multiple))))

        val alone = bigMove(window)
        assertTrue("the window's own EWMA band reads the move differently", alone.impactScore != withHistory.impactScore)
        val endsEarlier = requireNotNull(
            RuleBasedSignalModel.compute(window, ChartRange.SIX_MONTH, bandHistory = history.dropLast(1))
        ).reasons.first { it.model == "zscore" }
        assertEquals("a history ending on another bar is not used", alone.impactScore, endsEarlier.impactScore)
    }

    @Test
    fun `band closes come from the history only when it ends on the scored bar`() {
        val history = dailyCandles(List(300) { 100.0 + it })
        val window = history.takeLast(126)
        assertEquals(history.map { it.close }, RuleBasedSignalModel.bandCloses(window, history))
        assertEquals(window.map { it.close }, RuleBasedSignalModel.bandCloses(window, history.dropLast(1)))
        assertEquals(window.map { it.close }, RuleBasedSignalModel.bandCloses(window, emptyList()))
        assertEquals(window.map { it.close }, RuleBasedSignalModel.bandCloses(window, null))
        assertEquals(emptyList<Double>(), RuleBasedSignalModel.bandCloses(emptyList(), history))
    }

    @Test
    fun `daily bars are detected from the median gap`() {
        assertTrue(RuleBasedSignalModel.isDailyBars(candles(100.0, daily = true)))
        assertFalse(RuleBasedSignalModel.isDailyBars(candles(100.0, daily = false)))
        assertFalse(RuleBasedSignalModel.isDailyBars(candles(100.0, daily = true).take(1)))
        // Weekend gaps don't change the reading; neither does one long gap among 10-minute bars.
        val weekdays = (0 until 10).map { PriceCandle(start.plusDays((it + it / 5 * 2).toLong()), 1.0, 1.0, 1.0, 1.0, 1L) }
        assertTrue(RuleBasedSignalModel.isDailyBars(weekdays))
        val overnight = candles(100.0, daily = false).take(5) +
            candles(100.0, daily = false).take(5).map { it.copy(time = it.time.plusDays(1)) }
        assertFalse(RuleBasedSignalModel.isDailyBars(overnight))
        assertEquals(720L, RuleBasedSignalModel.DAILY_GAP_MINUTES)
    }
}
