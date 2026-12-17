package com.neop2p.data.escrow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1 (2026-12-17): the sweep's recorded-txid funding view.
 *
 * Testnet4 explorers have no address index (ALL_BUT_ADDRESS 404 gap), so the
 * address-recovery promote path and the cancel-branch deposit guard can never
 * see a deposit there — a confirmed funding tx sat un-promoted in-window and
 * the 30-min timeout sweep would have auto-cancelled it, stranding sats in the
 * 2-of-3 multisig. The recorded funding txid travels over /tx, which works on
 * every network, so the sweep consults it on every pass.
 *
 * [EscrowService.recordedFundingDecision] is the pure decision the sweep wires:
 *   - "PROMOTE"  — confirmed at >= required depth (in-window promotion).
 *   - "WAIT"     — confirmed but shallow (E8) or still in mempool: keep
 *                  FUNDING and make NO cancel decision this sweep.
 *   - "FALLBACK" — no view (explorer unreachable / no txid): the existing
 *                  address-index logic decides as before.
 */
class EscrowRecordedFundingDecisionTest {

    private fun tx(confirmed: Boolean, confirmations: Long) =
        ChainMonitor.TxInfo("fundingtx", confirmed, confirmations, 0L)

    @Test
    fun `confirmed at the required depth promotes in-window`() {
        // The testnet4 case: tx mined in the tip block -> confirmations = tip - height + 1 = 1.
        assertEquals("PROMOTE", EscrowService.recordedFundingDecision(tx(confirmed = true, confirmations = 1L), requiredConfirmations = 1))
    }

    @Test
    fun `confirmed at a deeper requirement promotes only at depth`() {
        assertEquals("PROMOTE", EscrowService.recordedFundingDecision(tx(confirmed = true, confirmations = 3L), requiredConfirmations = 3))
        assertEquals("WAIT", EscrowService.recordedFundingDecision(tx(confirmed = true, confirmations = 2L), requiredConfirmations = 3))
    }

    @Test
    fun `a mempool deposit waits and never cancels`() {
        // Broadcast but unconfirmed: funds may still land — cancelling here is
        // exactly the orphaning failure mode F1 removes.
        assertEquals("WAIT", EscrowService.recordedFundingDecision(tx(confirmed = false, confirmations = 0L), requiredConfirmations = 1))
    }

    @Test
    fun `required confirmations are coerced to at least one`() {
        assertEquals("PROMOTE", EscrowService.recordedFundingDecision(tx(confirmed = true, confirmations = 1L), requiredConfirmations = 0))
    }

    @Test
    fun `no view falls back to the address-index path`() {
        assertEquals("FALLBACK", EscrowService.recordedFundingDecision(null, requiredConfirmations = 1))
    }

    @Test
    fun `a confirmed recorded txid blocks the auto-cancel`() {
        // Testnet4 Gap B: the address-index guard is blind, /tx is not — a
        // confirmed deposit must survive the 30-min timeout sweep.
        assertTrue(EscrowService.recordedTxBlocksCancel(tx(confirmed = true, confirmations = 0L)))
    }

    @Test
    fun `dead or unknown recorded txids keep the legacy cancel`() {
        assertFalse(EscrowService.recordedTxBlocksCancel(tx(confirmed = false, confirmations = 0L)))
        assertFalse(EscrowService.recordedTxBlocksCancel(null))
    }
}