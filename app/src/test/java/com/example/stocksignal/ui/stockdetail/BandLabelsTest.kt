package com.example.stocksignal.ui.stockdetail

import com.example.stocksignal.domain.model.ChartRange
import com.example.stocksignal.domain.signal.UnusualMove
import com.example.stocksignal.ui.components.unusualMoveLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BandLabelsTest {

    @Test
    fun `held-back Sell note says how many rules agreed`() {
        assertEquals(
            "Sell held back: only 1 of the 7 rules points to Sell, and a Sell needs 3.",
            sellHeldBackLabel(1)
        )
        assertEquals(
            "Sell held back: only 2 of the 7 rules point to Sell, and a Sell needs 3.",
            sellHeldBackLabel(2)
        )
    }

    @Test
    fun `horizon labels read in plain words`() {
        assertEquals("1 week", bandHorizonLabel(5))
        assertEquals("3 weeks", bandHorizonLabel(21))
        assertEquals("3 months", bandHorizonLabel(63))
        assertEquals("10 trading days", bandHorizonLabel(10))
    }

    @Test
    fun `unusual move label shows the move, the multiple and the usual size`() {
        assertEquals(
            "Unusual move: +7.8% today, 3.4× its usual ±2.3%",
            unusualMoveLabel(UnusualMove(changePercent = 7.81, multiple = 3.44, usualPercent = 2.31))
        )
        assertEquals(
            "Unusual move: -6.0% today, 3.1× its usual ±1.9%",
            unusualMoveLabel(UnusualMove(changePercent = -6.0, multiple = 3.1, usualPercent = 1.94))
        )
    }

    @Test
    fun `the cone shows on daily-candle views only`() {
        assertTrue(ChartRange.SIX_MONTH.showsBandCone())
        assertTrue(ChartRange.ONE_YEAR.showsBandCone())
        assertTrue(ChartRange.FIVE_YEAR.showsBandCone())
        assertFalse(ChartRange.ONE_DAY.showsBandCone())
        assertFalse(ChartRange.FIVE_DAY.showsBandCone())
        assertFalse(ChartRange.ONE_MONTH.showsBandCone())
    }
}
