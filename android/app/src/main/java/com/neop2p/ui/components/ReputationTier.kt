package com.neop2p.ui.components

/**
 * Tier a Wilson-lower-bound reputation score falls into. The 0.9 / 0.5 cut matches
 * [ReputationBadge]'s historical thresholds, so color-coding is the ONLY behavior
 * change here. (OfferDetailScreen uses a 0.7 fair-cut with its own color logic —
 * unifying the two screens is a deliberate follow-up, not this task.)
 */
enum class ReputationTier { EXCELLENT, FAIR, POOR }

fun reputationTierFor(score: Float): ReputationTier = when {
    score >= 0.9f -> ReputationTier.EXCELLENT
    score >= 0.5f -> ReputationTier.FAIR
    else -> ReputationTier.POOR
}