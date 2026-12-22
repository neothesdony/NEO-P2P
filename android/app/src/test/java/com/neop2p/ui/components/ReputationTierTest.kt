package com.neop2p.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ReputationTierTest {
    @Test
    fun excellentAtOrAbove90() {
        assertEquals(ReputationTier.EXCELLENT, reputationTierFor(0.9f))
        assertEquals(ReputationTier.EXCELLENT, reputationTierFor(1.0f))
    }

    @Test
    fun fairBetween50And90() {
        assertEquals(ReputationTier.FAIR, reputationTierFor(0.5f))
        assertEquals(ReputationTier.FAIR, reputationTierFor(0.7f))
        assertEquals(ReputationTier.FAIR, reputationTierFor(0.89f))
    }

    @Test
    fun poorBelow50() {
        assertEquals(ReputationTier.POOR, reputationTierFor(0.49f))
        assertEquals(ReputationTier.POOR, reputationTierFor(0.0f))
    }
}