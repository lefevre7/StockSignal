package com.example.stocksignal.domain.model

import java.time.LocalDateTime

enum class NotificationEventType {
    MARKET_MOVER,
    WATCHLIST_SIGNAL,
    DIGEST
}

data class NotificationEvent(
    val id: String,
    val type: NotificationEventType,
    val ticker: String,
    val companyName: String?,
    val score: Int,
    val averageScore: Int?,
    val modeScore: Int?,
    val confidence: Int,
    val aiScore: Int? = null,
    val aiConfidence: Int? = null,
    val aiSummary: String? = null,
    val aiReasons: List<AiScoreReason> = emptyList(),
    val price: Double?,
    val percentChange: Double?,
    val generatedAt: LocalDateTime,
    val notifiedAt: LocalDateTime?,
    val deepLink: String?,
    val source: String,
    val delivered: Boolean,
    val reasons: List<SignalReason>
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
