package com.example.stocksignal.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.example.stocksignal.domain.signal.UnusualMove
import java.util.Locale

/** The unusual-move flag, shown on the stock detail screen and on watchlist cards. */
@Composable
fun UnusualMoveChip(move: UnusualMove, modifier: Modifier = Modifier) {
    TagChip(label = unusualMoveLabel(move), modifier = modifier)
}

/** For example "Unusual move: +7.8% today, 3.4× its usual ±2.3%". */
fun unusualMoveLabel(move: UnusualMove): String {
    val sign = if (move.changePercent >= 0) "+" else ""
    return "Unusual move: $sign${String.format(Locale.US, "%.1f", move.changePercent)}% today, " +
        "${String.format(Locale.US, "%.1f", move.multiple)}× its usual " +
        "±${String.format(Locale.US, "%.1f", move.usualPercent)}%"
}
