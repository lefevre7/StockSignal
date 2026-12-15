package com.example.stocksignal.domain.model

import java.time.LocalDateTime

data class SignalResult(
    val score: Int,
    val averageScore: Int,
    val modeScore: Int?,
    val confidence: Int,
    val aiScore: Int? = null,
    val aiConfidence: Int? = null,
    val aiSummary: String? = null,
    val aiReasons: List<AiScoreReason> = emptyList(),
    val reasons: List<SignalReason>,
    val modelScores: Map<String, Int>,
    val generatedAt: LocalDateTime,
    /**
     * True when the rules' score was in the Sell range but fewer than three rules pointed to Sell, so the
     * score was held at -29 (Hold). [averageScore] and [modeScore] keep the unadjusted values.
     */
    val sellHeldBack: Boolean = false
) {
    /**
     * The badge, tier, sorting and alerts use the rule-based score. Gemma's score, when there is one,
     * is shown on its own as the AI Score and no longer replaces it.
     */
    val displayScore: Int
        get() = score

    val displayConfidence: Int?
        get() = confidence

    val tier: SignalTier
        get() = SignalTier.fromScore(displayScore)
}
