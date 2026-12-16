package com.neop2p.data.escrow

import com.neop2p.domain.model.EscrowStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EscrowRecoveryPolicyTest {

    private val lock = 1_000L

    @Test
    fun `seller can recover only after maturity on a live escrow`() {
        assertFalse(EscrowRecoveryPolicy.canRecover(EscrowStatus.FUNDED, true, 999_000L, lock))
        assertTrue(EscrowRecoveryPolicy.canRecover(EscrowStatus.FUNDED, true, 1_000_000L, lock))
        assertFalse(EscrowRecoveryPolicy.canRecover(EscrowStatus.FUNDED, false, 1_000_000L, lock))
        assertFalse(EscrowRecoveryPolicy.canRecover(EscrowStatus.FUNDING, true, 1_000_000L, lock))
        assertFalse(EscrowRecoveryPolicy.canRecover(EscrowStatus.RELEASED, true, 1_000_000L, lock))
    }

    @Test
    fun `a v0 escrow has no recovery branch`() {
        assertFalse(EscrowRecoveryPolicy.canRecover(EscrowStatus.FUNDED, true, 1_000_000L, null))
    }

    @Test
    fun `undisputed live statuses are recoverable at maturity`() {
        // H-2 (2026-12-17 audit): DISPUTED is NO LONGER an undisputed-recoverable
        // live status — it needs maturity PLUS the dispute grace (tests below).
        val live = listOf(
            EscrowStatus.FUNDED,
            EscrowStatus.PAYMENT_PENDING,
            EscrowStatus.RECEIPT_SENT
        )
        for (s in live) {
            assertTrue("$s should be recoverable at maturity",
                EscrowRecoveryPolicy.canRecover(s, true, 1_000_000L, lock))
        }
        val notYet = listOf(
            EscrowStatus.FUNDING, EscrowStatus.SIGNED, EscrowStatus.CONFIRMING,
            EscrowStatus.RELEASED, EscrowStatus.REFUNDED, EscrowStatus.CANCELLED
        )
        for (s in notYet) {
            assertFalse("$s must not be recoverable",
                EscrowRecoveryPolicy.canRecover(s, true, 1_000_000L, lock))
        }
    }

    @Test
    fun `H-2 disputed escrow is NOT recoverable at maturity alone`() {
        // Maturity reached, dispute fresh: the seller must NOT be able to
        // reclaim while the dispute is live.
        assertFalse(EscrowRecoveryPolicy.canRecover(
            EscrowStatus.DISPUTED, true, 1_000_000L, lock, disputedAtMs = 999_000L))
    }

    @Test
    fun `H-2 disputed escrow becomes recoverable only after maturity plus grace`() {
        val grace = 14L * 24 * 60 * 60 * 1000
        val maturityMs = lock * 1000 // 1_000L seconds
        val disputedAt = maturityMs - grace / 2 // disputed mid-window
        // Before maturity+grace: blocked.
        assertFalse(EscrowRecoveryPolicy.canRecover(
            EscrowStatus.DISPUTED, true, maturityMs + grace - 1, lock, disputedAt))
        // At/after maturity+grace: allowed (anti-stranding preserved).
        assertTrue(EscrowRecoveryPolicy.canRecover(
            EscrowStatus.DISPUTED, true, maturityMs + grace, lock, disputedAt))
    }

    @Test
    fun `H-2 legacy disputed row without disputed_at fails closed`() {
        assertFalse(EscrowRecoveryPolicy.canRecover(
            EscrowStatus.DISPUTED, true, 10_000_000_000L, lock, disputedAtMs = null))
    }
}
